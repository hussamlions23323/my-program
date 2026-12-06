package com.pathfinder.r51os

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var obdSocket: BluetoothSocket? = null
    @Volatile private var obdRunning = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setGeolocationEnabled(true)
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(ObdBridge(), "AndroidOBD")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, true, false)
            }
        }

        requestPermissionsIfNeeded()
        webView.loadUrl("file:///android_asset/index.html")
    }

    inner class ObdBridge {
        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun connect() {
            if (obdRunning) return
            thread {
                try {
                    val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                    val adapter: BluetoothAdapter? = manager.adapter
                    if (adapter == null || !adapter.isEnabled) {
                        notifyStatus("شغّل البلوتوث أولاً واقترن بقطعة OBD2", false)
                        return@thread
                    }
                    val device = adapter.bondedDevices.firstOrNull { d ->
                        val n = (d.name ?: "").uppercase()
                        n.contains("OBD") || n.contains("ELM") || n.contains("VLINK") || n.contains("VGATE") || n.contains("CARISTA")
                    } ?: adapter.bondedDevices.firstOrNull()

                    if (device == null) {
                        notifyStatus("اقترن بقطعة OBD2 من إعدادات البلوتوث أولاً", false)
                        return@thread
                    }

                    val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
                    val socket = device.createRfcommSocketToServiceRecord(sppUuid)
                    adapter.cancelDiscovery()
                    socket.connect()
                    obdSocket = socket
                    obdRunning = true
                    notifyStatus("متصل بـ " + (device.name ?: "OBD2"), true)

                    val out = socket.outputStream
                    val inp = socket.inputStream
                    sendAt(out, inp, "ATZ")
                    sendAt(out, inp, "ATE0")
                    sendAt(out, inp, "ATSP0")

                    while (obdRunning && socket.isConnected) {
                        val rpmHex = sendAt(out, inp, "010C")
                        val spdHex = sendAt(out, inp, "010D")
                        val tmpHex = sendAt(out, inp, "0105")
                        val thrHex = sendAt(out, inp, "0111")
                        val voltStr = sendAt(out, inp, "ATRV")

                        val rpm = parseTwoByte(rpmHex, "410C")?.div(4)
                        val spd = parseOneByte(spdHex, "410D")
                        val tmp = parseOneByte(tmpHex, "4105")?.minus(40)
                        val thr = parseOneByte(thrHex, "4111")?.let { (it * 100) / 255 }
                        val volt = Regex("(\\d+\\.\\d+)").find(voltStr)?.value

                        val js = buildString {
                            append("window.onObdData({")
                            if (rpm != null) append("rpm:$rpm,")
                            if (spd != null) append("speed:$spd,")
                            if (tmp != null) append("coolant:$tmp,")
                            if (thr != null) append("throttle:$thr,")
                            if (volt != null) append("volt:'$volt'")
                            append("});")
                        }
                        runOnUiThread { webView.evaluateJavascript(js, null) }
                        Thread.sleep(350)
                    }
                } catch (e: Exception) {
                    obdRunning = false
                    notifyStatus("تعذر الاتصال بقطعة OBD2: تأكد أن السويتش شغال", false)
                }
            }
        }
    }

    private fun sendAt(out: OutputStream, inp: InputStream, cmd: String): String {
        out.write((cmd + "\r").toByteArray())
        out.flush()
        val sb = StringBuilder()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 1200) {
            if (inp.available() > 0) {
                val c = inp.read().toChar()
                if (c == '>') break
                sb.append(c)
            } else {
                Thread.sleep(20)
            }
        }
        return sb.toString().replace("\\s+".toRegex(), "").uppercase()
    }

    private fun parseOneByte(resp: String, prefix: String): Int? {
        val m = Regex(prefix + "([0-9A-F]{2})").find(resp) ?: return null
        return m.groupValues[1].toIntOrNull(16)
    }

    private fun parseTwoByte(resp: String, prefix: String): Int? {
        val m = Regex(prefix + "([0-9A-F]{4})").find(resp) ?: return null
        return m.groupValues[1].toIntOrNull(16)
    }

    private fun notifyStatus(msg: String, connected: Boolean) {
        val safe = msg.replace("'", "\\'")
        runOnUiThread {
            webView.evaluateJavascript("window.onObdStatus('$safe', $connected);", null)
        }
    }

    private fun requestPermissionsIfNeeded() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }

    override fun onDestroy() {
        obdRunning = false
        try { obdSocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )
    }
}
