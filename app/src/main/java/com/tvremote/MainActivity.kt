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
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebViewClient
import android.webkit.JavascriptInterface
import android.webkit.WebView
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Talks to the TV over Wi-Fi using the ADB protocol.
 * Fast path: keeps one "monkey" server running on the TV and sends key presses to it.
 * Slow path (fallback): "input keyevent", which starts a new Java program on the TV every time.
 */
class TvClient(private val dir: File) {
    @Volatile var state = "idle"          // idle, connecting, waiting, scanning, ready, error
    @Volatile var mode = "slow"           // fast or slow
    @Volatile var homePkg = ""
    @Volatile var lastError = ""
    @Volatile var foreground = false
    @Volatile var onIp: ((String) -> Unit)? = null
    @Volatile private var lastScan = 0L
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
                        if (lastError.isEmpty()) lastError = e2.javaClass.simpleName + ": " + e2.message
                        state = "error"
                    }
                }
                if (state != "ready") {
                    while (queue.tryReceive().isSuccess) { /* throw away stale presses */ }
                }
            }
        }
    }

    init {
        scope.launch {
            while (true) {
                delay(5000)
                if (foreground && host.isNotEmpty() && state == "error") connect(host)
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
            dadb = null
            mode = "slow"
            try {
                Socket().use { it.connect(InetSocketAddress(host, 5555), 2500) }
            } catch (e: ConnectException) {
                lastError = "The TV refused the connection on port 5555. Network debugging may be off (it can switch off after a restart)."
                throw e
            } catch (e: Exception) {
                lastError = "Can't reach the TV at $host. Is it on, and is this the right IP?"
                throw e
            }
            state = "waiting"   // TV answered; if it asks for approval, we wait here
            val d = Dadb.create(host, 5555, keyPair(), connectTimeout = 5000, keepAlive = true)
            d.shell("echo ok")
            dadb = d
            lastError = ""
        }
    }

    private fun upgradeFast(g: Int) {
        synchronized(lock) {
            if (g != gen) return
            val d = dadb ?: return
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

    private fun localPrefix(): String? {
        for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            for (a in Collections.list(ni.inetAddresses)) {
                if (a is Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) {
                    return a.hostAddress?.substringBeforeLast('.')
                }
            }
        }
        return null
    }

    /** Looks for devices on this Wi-Fi that have port 5555 open (your TV). */
    fun scan(): List<String> {
        val prefix = localPrefix() ?: return emptyList()
        val found = ConcurrentLinkedQueue<String>()
        val pool = Executors.newFixedThreadPool(64)
        for (i in 1..254) {
            pool.execute {
                val ip = "$prefix.$i"
                try {
                    Socket().use { it.connect(InetSocketAddress(ip, 5555), 700) }
                    found.add(ip)
                } catch (e: Exception) {
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(15, TimeUnit.SECONDS)
        return found.toList().sorted()
    }

    fun connect(ip: String) {
        host = ip
        val g = ++gen
        state = "connecting"
        scope.launch {
            try {
                open()
                if (g == gen) state = "ready"
                upgradeFast(g)
            } catch (e: Exception) {
                if (g != gen) return@launch
                if (lastError.isEmpty()) lastError = e.javaClass.simpleName + ": " + e.message
                state = "error"
                if (System.currentTimeMillis() - lastScan > 60000) {
                    lastScan = System.currentTimeMillis()
                    val msg = lastError
                    state = "scanning"
                    val found = scan()
                    if (g != gen) return@launch
                    lastError = msg
                    if (found.size == 1 && found[0] != ip) {
                        onIp?.invoke(found[0])
                        connect(found[0])
                    } else {
                        state = "error"
                    }
                }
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
        tv.onIp = { prefs.edit().putString("ip", it).apply() }
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t.name == "main") {
                oldHandler?.uncaughtException(t, e)
            } else {
                // a background network thread failed: don't crash the app, just reconnect
                tv.lastError = "Background error: " + e.javaClass.simpleName + ": " + e.message
                tv.state = "error"
            }
        }
        tv.homePkg = prefs.getString("home", "") ?: ""
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#070A16"))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                runOnUiThread { recreate() }
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onPause() {
        super.onPause()
        tv.foreground = false
    }

    override fun onResume() {
        super.onResume()
        tv.foreground = true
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
        fun lastError(): String = tv.lastError

        @JavascriptInterface
        fun scanTv() {
            Thread {
                val list = tv.scan()
                val json = list.joinToString(",", "[", "]") { "\"" + it + "\"" }
                web.post { web.evaluateJavascript("window.onTvs&&window.onTvs($json)", null) }
            }.start()
        }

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
