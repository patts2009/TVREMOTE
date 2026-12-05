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
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Talks to the TV over Wi-Fi using the ADB protocol.
 * Fast path: keeps one "monkey" server running on the TV and sends key presses to it.
 * Slow path (fallback): "input keyevent", which starts a new Java program on the TV every time.
 */
class TvClient(private val dir: File) {
    @Volatile var state = "idle"          // idle, connecting, ready, error
    @Volatile var mode = "slow"           // fast or slow
    @Volatile var homePkg = ""
    @Volatile private var host = ""
    @Volatile private var gen = 0
    private var dadb: Dadb? = null
    private var fwd: AutoCloseable? = null
    private var sock: Socket? = null
    private var inp: BufferedReader? = null
    private var out: OutputStream? = null
    private val lock = Any()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val queue = Channel<Int>(3)   // small on purpose: no old presses pile up

    init {
        scope.launch {
            for (code in queue) {
                if (state != "ready") continue
                try {
                    send(code)
                } catch (e: Exception) {
                    state = "connecting"
                    try {
                        open()
                        state = "ready"
                        send(code)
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

    private fun closeFast() {
        runCatching { sock?.close() }
        runCatching { fwd?.close() }
        sock = null; inp = null; out = null; fwd = null
    }

    private fun probe(): Boolean {
        return try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", FWD_PORT), 1000)
            s.soTimeout = 1500
            val w = s.getOutputStream()
            val r = BufferedReader(InputStreamReader(s.getInputStream()))
            w.write("sleep 1\n".toByteArray())
            w.flush()
            if (r.readLine() == "OK") {
                sock = s; out = w; inp = r
                true
            } else {
                s.close()
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun startFast(d: Dadb): Boolean {
        return try {
            fwd = d.tcpForward(FWD_PORT, 1080)
            if (probe()) return true
            val starters = listOf(
                "nohup monkey --port 1080 >/dev/null 2>&1 &",
                "monkey --port 1080 >/dev/null 2>&1 &"
            )
            for (cmd in starters) {
                d.shell(cmd)
                for (i in 0 until 8) {
                    Thread.sleep(600)
                    if (probe()) return true
                }
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    private fun open() {
        synchronized(lock) {
            closeFast()
            runCatching { dadb?.close() }
            val d = Dadb.create(host, 5555, keyPair(), connectTimeout = 5000)
            d.shell("echo ok")
            dadb = d
            mode = if (startFast(d)) "fast" else "slow"
        }
    }

    private fun goHome() {
        val d = dadb ?: throw IllegalStateException("not connected")
        val p = homePkg
        val cmd = "am start -a android.intent.action.MAIN -c android.intent.category.HOME" +
            (if (p.isNotEmpty()) " -p $p" else "")
        val r = d.shell(cmd)
        if (r.exitCode != 0 || r.output.contains("Error")) d.shell("input keyevent 3")
    }

    private fun send(code: Int) {
        if (code == 3) { goHome(); return }
        val w = out
        val r = inp
        if (mode == "fast" && w != null && r != null) {
            w.write("press $code\n".toByteArray())
            w.flush()
            val line = r.readLine() ?: throw IOException("closed")
            if (line.startsWith("OK")) return
        }
        val d = dadb ?: throw IllegalStateException("not connected")
        d.shell("input keyevent $code")
    }

    fun detectHomes(): List<String> {
        val d = dadb ?: return emptyList()
        val q = "-a android.intent.action.MAIN -c android.intent.category.HOME"
        val text = try {
            d.shell("cmd package query-activities --brief $q || pm query-activities --brief $q").output
        } catch (e: Exception) {
            return emptyList()
        }
        val re = Regex("""^[\w.]+/[\w.$]+$""")
        return text.lines().map { it.trim() }.filter { re.matches(it) }.map { it.substringBefore('/') }.distinct()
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

    companion object {
        const val FWD_PORT = 15870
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
        tv.homePkg = prefs.getString("home", "") ?: ""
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
        fun mode(): String = tv.mode

        @JavascriptInterface
        fun getHome(): String = prefs.getString("home", "") ?: ""

        @JavascriptInterface
        fun setHome(p: String) {
            val v = p.filter { it.isLetterOrDigit() || it == '.' || it == '_' }
            prefs.edit().putString("home", v).apply()
            tv.homePkg = v
        }

        @JavascriptInterface
        fun detectHomes() {
            Thread {
                val list = tv.detectHomes()
                val json = list.joinToString(",", "[", "]") { "\"" + it + "\"" }
                web.post { web.evaluateJavascript("window.onHomes&&window.onHomes($json)", null) }
            }.start()
        }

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
