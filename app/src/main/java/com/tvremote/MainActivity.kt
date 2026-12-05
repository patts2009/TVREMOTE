package com.tvremote

import android.annotation.SuppressLint
import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File

/** Talks to the TV over Wi-Fi using the ADB protocol. Keys are only sent when ready. */
class TvClient(private val dir: File) {
    @Volatile var state = "idle"          // idle, connecting, ready, error
    @Volatile private var host = ""
    @Volatile private var gen = 0
    private var dadb: Dadb? = null
    private val lock = Any()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val queue = Channel<Int>(3)   // small on purpose: no old presses pile up

    init {
        scope.launch {
            for (code in queue) {
                if (state != "ready") continue
                try {
                    dadb!!.shell("input keyevent $code")
                } catch (e: Exception) {
                    state = "connecting"
                    try {
                        open()
                        state = "ready"
                        dadb!!.shell("input keyevent $code")
                    } catch (e2: Exception) {
                        state = "error"
                    }
                }
                if (state != "ready") {
                    while (queue.tryReceive().isSuccess) { /* throw away stale presses */ }
                }
            }
        }
    }

    private fun keyPair(): AdbKeyPair {
        val priv = File(dir, "adbkey")
        val pub = File(dir, "adbkey.pub")
        if (!priv.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }

    private fun open() {
        synchronized(lock) {
            runCatching { dadb?.close() }
            val d = Dadb.create(host, 5555, keyPair())
            d.shell("echo ok")
            dadb = d
        }
    }

    fun connect(ip: String) {
        host = ip
        val g = ++gen
        state = "connecting"
        scope.launch {
            try {
                open()
                if (g == gen) state = "ready"
            } catch (e: Exception) {
                if (g == gen) state = "error"
            }
        }
    }

    fun press(code: Int) {
        if (state == "ready") queue.trySend(code)
    }
}

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var tv: TvClient
    private lateinit var prefs: SharedPreferences

    private fun ip(): String = prefs.getString("ip", "192.168.1.4") ?: "192.168.1.4"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("tv", MODE_PRIVATE)
        tv = TvClient(filesDir)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#070A16"))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (tv.state == "idle" || tv.state == "error") tv.connect(ip())
    }

    override fun onBackPressed() {
        web.evaluateJavascript("(window.__back && window.__back())") { r ->
            if (r != "true") finish()
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun press(code: Int, haptic: Boolean) {
            tv.press(code)
            if (haptic) web.post { web.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
        }

        @JavascriptInterface
        fun status(): String = tv.state

        @JavascriptInterface
        fun getIp(): String = ip()

        @JavascriptInterface
        fun setIp(value: String) {
            val v = value.trim()
            if (v.isEmpty()) return
            prefs.edit().putString("ip", v).apply()
            tv.connect(v)
        }

        @JavascriptInterface
        fun retry() {
            tv.connect(ip())
        }

        @JavascriptInterface
        fun systemDark(): Boolean {
            val m = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return m == Configuration.UI_MODE_NIGHT_YES
        }

        @JavascriptInterface
        fun setChrome(bg: String, darkBg: Boolean) {
            runOnUiThread {
                val c = Color.parseColor(bg)
                window.statusBarColor = c
                window.navigationBarColor = c
                web.setBackgroundColor(c)
                var f = 0
                if (!darkBg) {
                    if (Build.VERSION.SDK_INT >= 23) f = f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    if (Build.VERSION.SDK_INT >= 26) f = f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
                window.decorView.systemUiVisibility = f
            }
        }
    }
}
