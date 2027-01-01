package dev.showon

import android.app.Activity
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.math.max

/** Shows another phone's screen: listens on the Wi-Fi network, decodes H.264 and draws it full screen. */
class ReceiverActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var videoView: AspectSurfaceView
    private lateinit var status: TextView

    private val surfaceLock = Object()

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var closed = true

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var client: Socket? = null

    private var serverThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoView = AspectSurfaceView(this)
        videoView.holder.addCallback(this)
        root.addView(
            videoView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            val pad = (32 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        root.addView(
            status,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        root.setOnClickListener { hideSystemBars() }
        setContentView(root)
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    override fun onStart() {
        super.onStart()
        closed = false
        status.text = "Starting…"
        status.visibility = View.VISIBLE
        serverThread = Thread({ serve() }, "mirror-server").also { it.start() }
    }

    override fun onStop() {
        super.onStop()
        closed = true
        unregisterNsd()
        try { server?.close() } catch (_: Exception) {}
        try { client?.close() } catch (_: Exception) {}
        synchronized(surfaceLock) { surfaceLock.notifyAll() }
        serverThread = null
    }

    // --- Surface ---

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(surfaceLock) {
            surface = holder.surface
            surfaceLock.notifyAll()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(surfaceLock) { surface = null }
        // The decoder can't outlive its surface; drop the connection.
        try { client?.close() } catch (_: Exception) {}
    }

    private fun awaitSurface(): Surface? {
        synchronized(surfaceLock) {
            while (surface == null && !closed) surfaceLock.wait(200)
            return surface
        }
    }

    // --- Networking ---

    private fun serve() {
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            try {
                ss.bind(InetSocketAddress(Protocol.PORT))
            } catch (_: IOException) {
                ss.bind(InetSocketAddress(0)) // fixed port busy; take any free one
            }
            server = ss
            if (closed) return
            val port = ss.localPort
            runOnUiThread {
                registerNsd(port)
                showWaiting(port)
            }
            while (!closed) {
                val c = ss.accept()
                client = c
                runOnUiThread { status.visibility = View.GONE }
                try {
                    c.tcpNoDelay = true
                    handleClient(c)
                } catch (_: Exception) {
                } finally {
                    try { c.close() } catch (_: Exception) {}
                    client = null
                }
                if (!closed) runOnUiThread {
                    videoView.setVideoSize(0, 0)
                    showWaiting(port)
                }
            }
        } catch (e: Exception) {
            if (!closed) runOnUiThread { status.text = "Couldn't start receiving:\n${e.message}" }
        } finally {
            try { ss.close() } catch (_: Exception) {}
        }
    }

    private fun showWaiting(port: Int) {
        val ip = Net.localIpv4(this)
        val address = when {
            ip == null -> "(connect this tablet to Wi-Fi)"
            port == Protocol.PORT -> ip
            else -> "$ip:$port"
        }
        status.text = "Ready to show a screen\n\n" +
                "On your phone, open showon and tap\n" +
                "“${Net.deviceName(this)}”\n\n" +
                "or type this address:\n$address"
        status.visibility = View.VISIBLE
    }

    private fun handleClient(socket: Socket) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
        if (input.readInt() != Protocol.MAGIC) return

        var decoder: MediaCodec? = null
        val info = MediaCodec.BufferInfo()
        var buffer = ByteArray(512 * 1024)
        try {
            while (!closed) {
                when (input.readUnsignedByte()) {
                    Protocol.TYPE_CONFIG -> {
                        val w = input.readInt()
                        val h = input.readInt()
                        val len = input.readInt()
                        if (len !in 1..Protocol.MAX_FRAME_BYTES || w <= 0 || h <= 0) throw IOException("bad config")
                        val csd = ByteArray(len)
                        input.readFully(csd)

                        decoder?.let { release(it) }
                        decoder = null
                        runOnUiThread { videoView.setVideoSize(w, h) }
                        val s = awaitSurface() ?: return
                        val d = createDecoder(w, h, s)
                        decoder = d
                        queue(d, csd, csd.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, info)
                    }
                    Protocol.TYPE_FRAME -> {
                        val pts = input.readLong()
                        val key = input.readByte().toInt() != 0
                        val len = input.readInt()
                        if (len !in 0..Protocol.MAX_FRAME_BYTES) throw IOException("bad frame")
                        if (buffer.size < len) buffer = ByteArray(len)
                        input.readFully(buffer, 0, len)
                        decoder?.let {
                            queue(it, buffer, len, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0, info)
                        }
                    }
                    else -> throw IOException("unknown packet")
                }
            }
        } finally {
            decoder?.let { release(it) }
        }
    }

    private fun createDecoder(width: Int, height: Int, surface: Surface): MediaCodec {
        fun format(lowLatency: Boolean) =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max(width * height, 1 shl 20))
                if (lowLatency && Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }

        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format(true), surface, null, 0)
        } catch (_: Exception) {
            codec.reset()
            codec.configure(format(false), surface, null, 0)
        }
        codec.start()
        return codec
    }

    private fun queue(
        codec: MediaCodec, data: ByteArray, length: Int, ptsUs: Long, flags: Int, info: MediaCodec.BufferInfo
    ) {
        for (attempt in 0 until 50) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val input = codec.getInputBuffer(index) ?: return
                input.clear()
                input.put(data, 0, length)
                codec.queueInputBuffer(index, 0, length, ptsUs, flags)
                break
            }
            drain(codec, info)
        }
        drain(codec, info)
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index >= 0 -> codec.releaseOutputBuffer(index, true)
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> {} // format / buffers changed: keep draining
            }
        }
    }

    private fun release(codec: MediaCodec) {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }

    // --- Discovery (so the phone can find this tablet by name) ---

    private fun registerNsd(port: Int) {
        if (closed) return
        val manager = getSystemService(NsdManager::class.java) ?: return
        val info = NsdServiceInfo().apply {
            serviceName = Net.deviceName(this@ReceiverActivity)
            serviceType = Protocol.SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = manager
            nsdListener = listener
        } catch (_: Exception) {
        }
    }

    private fun unregisterNsd() {
        val manager = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        if (manager != null && listener != null) {
            try { manager.unregisterService(listener) } catch (_: Exception) {}
        }
    }
}
