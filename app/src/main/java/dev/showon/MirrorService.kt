package dev.showon

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.widget.Toast
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/** Captures the screen, encodes it as H.264 and streams it to a receiver over TCP. */
class MirrorService : Service() {

    companion object {
        const val ACTION_START = "dev.showon.START"
        const val ACTION_STOP = "dev.showon.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_NAME = "name"

        private const val CHANNEL_ID = "mirror"
        private const val NOTIFICATION_ID = 1
        private const val MAX_LONG_SIDE = 1920
        private const val BIT_RATE = 8_000_000
        private const val FRAME_RATE = 30

        @Volatile
        var running = false
            private set

        /** Called on the main thread when sharing starts or stops. */
        var onStateChanged: (() -> Unit)? = null
    }

    private data class CaptureSize(val width: Int, val height: Int, val dpi: Int)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var worker: Thread? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var socket: Socket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> shutdown()
            ACTION_START -> start(intent)
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        if (worker != null) return
        val host = intent.getStringExtra(EXTRA_HOST)
        val port = intent.getIntExtra(EXTRA_PORT, Protocol.PORT)
        val name = intent.getStringExtra(EXTRA_NAME) ?: host
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }

        // Must be in the foreground (type mediaProjection) before getMediaProjection().
        startForeground(
            NOTIFICATION_ID,
            buildNotification(name ?: "receiver"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        if (host == null || data == null) {
            finish()
            return
        }
        val projection = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            null
        }
        if (projection == null) {
            toast("Screen capture was not allowed")
            finish()
            return
        }

        stopping = false
        running = true
        notifyState()
        worker = Thread({ stream(host, port, projection) }, "mirror-stream").also { it.start() }
    }

    private fun shutdown() {
        stopping = true
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        if (worker == null) finish()
    }

    private fun finish() {
        running = false
        worker = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        notifyState()
    }

    private fun stream(host: String, port: Int, projection: MediaProjection) {
        val callbackThread = HandlerThread("mirror-callbacks").apply { start() }
        val handler = Handler(callbackThread.looper)
        val displayManager = getSystemService(DisplayManager::class.java)
        val sizeChanged = AtomicBoolean(false)
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) sizeChanged.set(true)
            }
        }

        var encoder: MediaCodec? = null
        var inputSurface: Surface? = null
        var virtualDisplay: VirtualDisplay? = null
        var error: String? = null

        try {
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopping = true
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                }
            }, handler)

            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 5000)
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
            out.writeInt(Protocol.MAGIC)
            out.flush()

            displayManager.registerDisplayListener(displayListener, handler)

            val codecName = pickEncoder()
            var size = captureSize(codecName)
            var enc = createEncoder(codecName, size)
            var surface = enc.createInputSurface()
            enc.start()
            encoder = enc
            inputSurface = surface

            val vd = projection.createVirtualDisplay(
                "showon", size.width, size.height, size.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, handler
            ) ?: throw IllegalStateException("Could not create capture display")
            virtualDisplay = vd

            val info = MediaCodec.BufferInfo()
            while (!stopping) {
                if (sizeChanged.getAndSet(false)) {
                    val newSize = captureSize(codecName)
                    if (newSize.width != size.width || newSize.height != size.height) {
                        // Rotation: restart the encoder at the new size.
                        size = newSize
                        vd.surface = null
                        enc.stop()
                        enc.release()
                        surface.release()
                        enc = createEncoder(codecName, size)
                        surface = enc.createInputSurface()
                        enc.start()
                        encoder = enc
                        inputSurface = surface
                        vd.resize(size.width, size.height, size.dpi)
                        vd.surface = surface
                    }
                }

                val index = enc.dequeueOutputBuffer(info, 100_000)
                if (index < 0) continue
                val buffer = enc.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        out.writeByte(Protocol.TYPE_CONFIG)
                        out.writeInt(size.width)
                        out.writeInt(size.height)
                        out.writeInt(bytes.size)
                        out.write(bytes)
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        out.writeByte(Protocol.TYPE_FRAME)
                        out.writeLong(info.presentationTimeUs)
                        out.writeByte(if (key) 1 else 0)
                        out.writeInt(bytes.size)
                        out.write(bytes)
                    }
                    out.flush()
                }
                enc.releaseOutputBuffer(index, false)
            }
        } catch (e: Exception) {
            if (!stopping) error = e.message ?: e.javaClass.simpleName
        } finally {
            try { virtualDisplay?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { inputSurface?.release() } catch (_: Exception) {}
            try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
            try { projection.stop() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            callbackThread.quitSafely()
            mainHandler.post {
                if (error != null) toast("Screen sharing stopped: $error")
                finish()
            }
        }
    }

    private fun pickEncoder(): String? {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
        }
        return (candidates.firstOrNull { it.isHardwareAccelerated } ?: candidates.firstOrNull())?.name
    }

    private fun captureSize(codecName: String?): CaptureSize {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        val scale = min(1f, MAX_LONG_SIDE.toFloat() / max(metrics.widthPixels, metrics.heightPixels))
        var w = align16(metrics.widthPixels * scale)
        var h = align16(metrics.heightPixels * scale)

        val caps = codecName?.let { name ->
            try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .firstOrNull { it.name == name }
                    ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    ?.videoCapabilities
            } catch (_: Exception) {
                null
            }
        }
        while (caps != null && !caps.isSizeSupported(w, h) && max(w, h) > 320) {
            w = align16(w * 0.85f)
            h = align16(h * 0.85f)
        }
        return CaptureSize(w, h, metrics.densityDpi)
    }

    private fun align16(v: Float): Int = max(16, (v.toInt() / 16) * 16)

    private fun createEncoder(codecName: String?, size: CaptureSize): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Keep sending frames when the screen is static so the receiver stays current.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val codec = if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return codec
    }

    private fun buildNotification(target: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen sharing", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Sharing your screen")
            .setContentText("to $target")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification), "Stop", stopIntent
                ).build()
            )
            .build()
    }

    private fun toast(message: String) {
        mainHandler.post { Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show() }
    }

    private fun notifyState() {
        mainHandler.post { onStateChanged?.invoke() }
    }
}
