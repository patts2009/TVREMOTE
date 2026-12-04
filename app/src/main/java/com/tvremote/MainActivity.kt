package com.tvremote

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Input
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mobile.dadb.AdbKeyPair
import dev.mobile.dadb.Dadb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

private val Bg = Color(0xFF0B0B0C)
private val Surf = Color(0xFF141416)
private val Surf2 = Color(0xFF1D1D20)
private val Line = Color(0xFF29292D)
private val Txt = Color(0xFFD9D9DC)
private val Dim = Color(0xFF7A7A80)
private val Acc = Color(0xFFFF6A3D)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { RemoteScreen() }
    }
}

/** Talks to the TV over Wi-Fi using the ADB protocol (no laptop needed). */
class TvClient(private val dir: File) {
    val connected = MutableStateFlow(false)
    private var dadb: Dadb? = null
    private var host = ""
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val queue = Channel<Int>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (code in queue) {
                try {
                    send(code)
                } catch (e: Exception) {
                    connected.value = false
                    try {
                        open()
                        send(code)
                    } catch (_: Exception) {
                    }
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
        runCatching { dadb?.close() }
        val d = Dadb.create(host, 5555, keyPair())
        d.shell("echo ok")
        dadb = d
        connected.value = true
    }

    private fun send(code: Int) {
        val d = dadb ?: throw IllegalStateException("not connected")
        d.shell("input keyevent $code")
    }

    fun connect(ip: String) {
        host = ip
        scope.launch {
            connected.value = false
            try {
                open()
            } catch (_: Exception) {
                connected.value = false
            }
        }
    }

    fun press(code: Int) {
        queue.trySend(code)
    }
}

@Composable
fun KeyBtn(
    tv: TvClient,
    code: Int,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    repeat: Boolean = false,
    flat: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, label = "press")
    val fill = if (flat) Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
    else Brush.linearGradient(listOf(Surf2, Surf))
    Box(
        modifier = modifier
            .scale(scale)
            .clip(shape)
            .background(fill)
            .border(1.dp, if (pressed) Acc else if (flat) Color.Transparent else Line, shape)
            .pointerInput(code) {
                detectTapGestures(onPress = {
                    pressed = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    tv.press(code)
                    val job = if (repeat) scope.launch {
                        delay(450)
                        while (true) {
                            tv.press(code)
                            delay(130)
                        }
                    } else null
                    tryAwaitRelease()
                    job?.cancel()
                    pressed = false
                })
            },
        contentAlignment = Alignment.Center,
        content = content
    )
}

@Composable
fun PillContent(icon: ImageVector, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, contentDescription = label, tint = Txt, modifier = Modifier.size(22.dp))
        Text(label.uppercase(), color = Dim, fontSize = 10.sp, letterSpacing = 1.6.sp)
    }
}

@Composable
fun RemoteScreen() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("tv", Context.MODE_PRIVATE) }
    val tv = remember { TvClient(ctx.filesDir) }
    var ip by remember { mutableStateOf(prefs.getString("ip", "192.168.1.4") ?: "192.168.1.4") }
    var tries by remember { mutableStateOf(0) }
    var dialog by remember { mutableStateOf(false) }
    val connected by tv.connected.collectAsState()

    LaunchedEffect(ip, tries) { tv.connect(ip) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .systemBarsPadding()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("MI TV  ·  REMOTE", color = Dim, fontSize = 11.sp, letterSpacing = 3.sp)
            Box(
                Modifier.size(32.dp).clickable { dialog = true },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(if (connected) Acc else Color(0xFF444444))
                )
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            KeyBtn(tv, 26, Modifier.size(56.dp), CircleShape) {
                Icon(Icons.Rounded.PowerSettingsNew, "Power", tint = Acc, modifier = Modifier.size(24.dp))
            }
            KeyBtn(tv, 178, Modifier.weight(1f).height(56.dp)) { PillContent(Icons.Rounded.Input, "Input") }
            KeyBtn(tv, 176, Modifier.weight(1f).height(56.dp)) { PillContent(Icons.Rounded.Settings, "Settings") }
        }

        Box(
            Modifier
                .size(260.dp)
                .clip(CircleShape)
                .background(Brush.radialGradient(listOf(Color(0xFF1F1F22), Color(0xFF101012))))
                .border(1.dp, Line, CircleShape)
        ) {
            KeyBtn(tv, 19, Modifier.align(Alignment.TopCenter).padding(top = 10.dp).size(72.dp), CircleShape, repeat = true, flat = true) {
                Icon(Icons.Rounded.KeyboardArrowUp, "Up", tint = Dim, modifier = Modifier.size(36.dp))
            }
            KeyBtn(tv, 20, Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).size(72.dp), CircleShape, repeat = true, flat = true) {
                Icon(Icons.Rounded.KeyboardArrowDown, "Down", tint = Dim, modifier = Modifier.size(36.dp))
            }
            KeyBtn(tv, 21, Modifier.align(Alignment.CenterStart).padding(start = 10.dp).size(72.dp), CircleShape, repeat = true, flat = true) {
                Icon(Icons.Rounded.KeyboardArrowLeft, "Left", tint = Dim, modifier = Modifier.size(36.dp))
            }
            KeyBtn(tv, 22, Modifier.align(Alignment.CenterEnd).padding(end = 10.dp).size(72.dp), CircleShape, repeat = true, flat = true) {
                Icon(Icons.Rounded.KeyboardArrowRight, "Right", tint = Dim, modifier = Modifier.size(36.dp))
            }
            KeyBtn(tv, 23, Modifier.align(Alignment.Center).size(100.dp), CircleShape) {
                Text("OK", color = Txt, fontSize = 15.sp, fontWeight = FontWeight.Medium, letterSpacing = 3.sp)
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            KeyBtn(tv, 4, Modifier.weight(1f).height(56.dp)) { PillContent(Icons.Rounded.ArrowBack, "Back") }
            KeyBtn(tv, 3, Modifier.weight(1f).height(56.dp)) { PillContent(Icons.Rounded.Home, "Home") }
            KeyBtn(tv, 82, Modifier.weight(1f).height(56.dp)) { PillContent(Icons.Rounded.Menu, "Menu") }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            KeyBtn(tv, 89, Modifier.weight(1f).height(50.dp), RoundedCornerShape(16.dp)) {
                Icon(Icons.Rounded.FastRewind, "Rewind", tint = Txt)
            }
            KeyBtn(tv, 85, Modifier.weight(1f).height(50.dp), RoundedCornerShape(16.dp)) {
                Icon(Icons.Rounded.PlayArrow, "Play or pause", tint = Txt)
            }
            KeyBtn(tv, 90, Modifier.weight(1f).height(50.dp), RoundedCornerShape(16.dp)) {
                Icon(Icons.Rounded.FastForward, "Fast forward", tint = Txt)
            }
        }

        Row(
            Modifier.fillMaxWidth().height(120.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(28.dp))
                    .background(Surf)
                    .border(1.dp, Line, RoundedCornerShape(28.dp))
            ) {
                KeyBtn(tv, 24, Modifier.weight(1f).fillMaxWidth(), RoundedCornerShape(0.dp), repeat = true, flat = true) {
                    Icon(Icons.Rounded.Add, "Volume up", tint = Txt, modifier = Modifier.size(26.dp))
                }
                KeyBtn(tv, 25, Modifier.weight(1f).fillMaxWidth(), RoundedCornerShape(0.dp), repeat = true, flat = true) {
                    Icon(Icons.Rounded.Remove, "Volume down", tint = Txt, modifier = Modifier.size(26.dp))
                }
            }
            KeyBtn(tv, 164, Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(28.dp)) {
                PillContent(Icons.Rounded.VolumeOff, "Mute")
            }
        }
    }

    if (dialog) {
        var text by remember { mutableStateOf(ip) }
        AlertDialog(
            onDismissRequest = { dialog = false },
            containerColor = Surf,
            title = { Text("TV IP address", color = Txt) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(color = Txt)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ip = text.trim()
                    prefs.edit().putString("ip", ip).apply()
                    tries++
                    dialog = false
                }) { Text("Connect", color = Acc) }
            }
        )
    }
}
