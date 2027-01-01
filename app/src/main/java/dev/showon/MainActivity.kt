package dev.showon

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQUEST_CAPTURE = 1
    }

    private lateinit var receiversBox: LinearLayout
    private lateinit var searchingText: TextView
    private lateinit var addressInput: EditText
    private lateinit var stopButton: Button

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val found = LinkedHashMap<String, Pair<String, Int>>() // name -> (host, port)
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private var pendingHost: String? = null
    private var pendingPort = Protocol.PORT
    private var pendingName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }

        fun heading(text: String) = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(24), 0, dp(8))
        }

        fun body(text: String) = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(8))
        }

        column.addView(heading("View another screen here"))
        column.addView(body("Use this on the tablet. It waits for a phone on the same Wi-Fi."))
        column.addView(Button(this).apply {
            text = "Show a phone's screen on this device"
            setOnClickListener { startActivity(Intent(this@MainActivity, ReceiverActivity::class.java)) }
        })

        column.addView(heading("Share this screen"))
        searchingText = body("Looking for devices on your Wi-Fi…")
        column.addView(searchingText)
        receiversBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(receiversBox)

        column.addView(body("Or type the address shown on the tablet:").apply { setPadding(0, dp(16), 0, dp(4)) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addressInput = EditText(this).apply {
            hint = "e.g. 192.168.1.23"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSingleLine()
            setOnEditorActionListener { _, _, _ -> connectManual(); true }
        }
        row.addView(addressInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "Share"
            setOnClickListener { connectManual() }
        })
        column.addView(row)

        stopButton = Button(this).apply {
            text = "Stop sharing"
            visibility = View.GONE
            setOnClickListener {
                startService(Intent(this@MainActivity, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
            }
        }
        column.addView(stopButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(24) })

        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onStart() {
        super.onStart()
        MirrorService.onStateChanged = { refreshState() }
        refreshState()
        startDiscovery()
    }

    override fun onStop() {
        super.onStop()
        MirrorService.onStateChanged = null
        stopDiscovery()
    }

    private fun refreshState() {
        stopButton.visibility = if (MirrorService.running) View.VISIBLE else View.GONE
    }

    // --- Discovery ---

    private fun startDiscovery() {
        val manager = getSystemService(NsdManager::class.java) ?: return
        found.clear()
        resolveQueue.clear()
        resolving = false
        render()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runOnUiThread { searchingText.text = "Can't search automatically. Type the tablet's address below." }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                runOnUiThread {
                    resolveQueue.addLast(serviceInfo)
                    pumpResolve()
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                runOnUiThread {
                    found.remove(serviceInfo.serviceName)
                    render()
                }
            }
        }
        try {
            manager.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = manager
            discoveryListener = listener
        } catch (_: Exception) {
        }
    }

    private fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        nsdManager = null
        discoveryListener = null
        if (manager != null && listener != null) {
            try { manager.stopServiceDiscovery(listener) } catch (_: Exception) {}
        }
    }

    private fun pumpResolve() {
        if (resolving) return
        val manager = nsdManager ?: return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                runOnUiThread {
                    resolving = false
                    pumpResolve()
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                val host = serviceInfo.host?.hostAddress
                runOnUiThread {
                    if (host != null) {
                        found[serviceInfo.serviceName] = host to serviceInfo.port
                        render()
                    }
                    resolving = false
                    pumpResolve()
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            manager.resolveService(next, listener)
        } catch (_: Exception) {
            resolving = false
        }
    }

    private fun render() {
        receiversBox.removeAllViews()
        searchingText.text = if (found.isEmpty()) {
            "Looking for devices on your Wi-Fi…\n" +
            "(Open showon on the tablet " +
            "and tap “Show a phone's screen”.)"
        } else {
            "Tap a device to share your screen with it:"
        }
        for ((name, target) in found) {
            receiversBox.addView(Button(this).apply {
                text = "$name\n${target.first}"
                isAllCaps = false
                setOnClickListener { requestShare(target.first, target.second, name) }
            })
        }
    }

    // --- Sharing ---

    private fun connectManual() {
        val raw = addressInput.text.toString().trim()
        if (raw.isEmpty()) {
            Toast.makeText(this, "Type the address shown on the tablet", Toast.LENGTH_SHORT).show()
            return
        }
        var host = raw
        var port = Protocol.PORT
        val colon = raw.lastIndexOf(':')
        if (colon > 0) {
            raw.substring(colon + 1).toIntOrNull()?.let {
                host = raw.substring(0, colon)
                port = it
            }
        }
        requestShare(host, port, host)
    }

    private fun requestShare(host: String, port: Int, name: String) {
        if (MirrorService.running) {
            Toast.makeText(this, "Already sharing. Tap “Stop sharing” first.", Toast.LENGTH_SHORT).show()
            return
        }
        pendingHost = host
        pendingPort = port
        pendingName = name
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Always capture the whole screen: on Android 14+ this skips the "single app" option.
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        startActivityForResult(captureIntent, REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        val host = pendingHost
        if (resultCode != RESULT_OK || data == null || host == null) {
            Toast.makeText(this, "Screen sharing was cancelled", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, MirrorService::class.java)
            .setAction(MirrorService.ACTION_START)
            .putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(MirrorService.EXTRA_DATA, data)
            .putExtra(MirrorService.EXTRA_HOST, host)
            .putExtra(MirrorService.EXTRA_PORT, pendingPort)
            .putExtra(MirrorService.EXTRA_NAME, pendingName)
        startForegroundService(intent)
        Toast.makeText(this, "Sharing to $pendingName", Toast.LENGTH_SHORT).show()
    }
}
