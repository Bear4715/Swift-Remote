package com.swiftremote.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Ink = Color(0xFF0D1119)
private val Panel = Color(0xFF192231)
private val Panel2 = Color(0xFF243247)
private val Blue = Color(0xFF67B0FF)
private val Mint = Color(0xFF78E0B5)

class MainActivity : ComponentActivity() {
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNeededPermissions()
        setContent { SwiftRemoteScreen() }
    }

    private fun requestNeededPermissions() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }
}

@Composable
fun SwiftRemoteScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("Ready to find your Haier TV") }
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results.values.all { it }) status = "Nearby devices permission granted. Enable Bluetooth HID again."
        else status = "Bluetooth permissions were denied. Wi-Fi remote remains available."
    }
    val haptic = LocalHapticFeedback.current
    var scanning by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf(emptyList<TvEndpoint>()) }
    var selected by remember { mutableStateOf<TvEndpoint?>(null) }
    var manualHost by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf<PairingSession?>(null) }
    var showCodeDialog by remember { mutableStateOf(false) }
    var pairingCode by remember { mutableStateOf("") }
    var typedText by remember { mutableStateOf("") }
    var paired by remember { mutableStateOf(TvIdentity.pairedTvCertificate(context) != null) }
    var session by remember { mutableStateOf<RemoteSession?>(null) }
    var bluetoothStatus by remember { mutableStateOf("Bluetooth HID not started") }
    var bluetooth by remember { mutableStateOf<BluetoothHidRemote?>(null) }
    var useBluetooth by remember { mutableStateOf(false) }
    var autoReconnect by remember { mutableStateOf(true) }
    var reconnecting by remember { mutableStateOf(false) }
    var reconnectJob by remember { mutableStateOf<Job?>(null) }
    var manualDisconnect by remember { mutableStateOf(false) }
    val host = selected?.host ?: manualHost.trim()
    val btConnected = bluetoothStatus.startsWith("Bluetooth connected", ignoreCase = true)
    val rustVersion = remember { if (NativeCore.available) runCatching { NativeCore.nativeVersion() }.getOrNull() else null }
    val microphonePermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = if (granted) "Microphone permission granted. Press and hold VOICE to talk." else "Microphone permission denied. Voice search is unavailable."
    }


    fun scheduleReconnect(targetHost: String) {
        if (!autoReconnect || manualDisconnect || useBluetooth || targetHost.isBlank()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            reconnecting = true
            var waitSeconds = 1L
            repeat(8) { attempt ->
                if (!autoReconnect || manualDisconnect || useBluetooth || session != null) {
                    reconnecting = false
                    return@launch
                }
                status = "Connection lost. Reconnecting (${attempt + 1}/8)…"
                delay(waitSeconds * 1000L)
                if (!autoReconnect || manualDisconnect || useBluetooth) {
                    reconnecting = false
                    return@launch
                }
                try {
                    val restored = TvRemoteProtocol.connect(context, targetHost) { retryReason ->
                        scope.launch {
                            session = null
                            status = "Connection lost again: $retryReason"
                            scheduleReconnect(targetHost)
                        }
                    }
                    session = restored
                    status = "Reconnected securely to $targetHost"
                    reconnecting = false
                    return@launch
                } catch (_: Throwable) {
                    waitSeconds = (waitSeconds * 2).coerceAtMost(15L)
                }
            }
            reconnecting = false
            if (session == null) status = "Automatic reconnection stopped. Tap Connect to retry."
        }
    }

    fun connectWithRecovery(targetHost: String) {
        scope.launch {
            if (targetHost.isBlank() || !paired) return@launch
            manualDisconnect = false
            busy = true
            try {
                session?.close()
                session = TvRemoteProtocol.connect(context, targetHost) { reason ->
                    scope.launch {
                        session = null
                        status = "Disconnected: $reason"
                        scheduleReconnect(targetHost)
                    }
                }
                status = "Connected securely to $targetHost"
                useBluetooth = false
            } catch (e: Throwable) {
                status = e.message ?: "Connection failed"
            } finally { busy = false }
        }
    }

    fun sendTextNow() {
        val active = session
        val text = typedText
        if (active == null) { status = "Connect to your TV first"; return }
        scope.launch(Dispatchers.IO) {
            runCatching { active.sendText(text) }
                .onSuccess { scope.launch { typedText = ""; status = "Text sent to TV" } }
                .onFailure { scope.launch { status = it.message ?: "Text send failed" } }
        }
    }

    fun launchApp(uri: String) {
        val active = session ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { active.launchApp(uri) }
                .onFailure { scope.launch { status = it.message ?: "Could not launch app" } }
        }
    }

    fun sendKey(keyCode: Int) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (useBluetooth) {
            bluetooth?.sendKey(keyCode)
            return
        }
        val active = session
        if (active == null) { status = "Connect to your TV first"; return }
        scope.launch(Dispatchers.IO) {
            runCatching { active.sendKey(keyCode) }
                .onFailure { scope.launch { status = it.message ?: "Command failed" } }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pairing?.close()
            session?.close()
            bluetooth?.close()
            reconnectJob?.cancel()
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Blue, background = Ink, surface = Panel, onSurface = Color.White,
        secondary = Mint, surfaceVariant = Panel2
    )) {
        Surface(Modifier.fillMaxSize(), color = Ink) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("SwiftRemote", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold)
                        Text("HAIER MATRIX · ANDROID TV 14", color = Color(0xFF9BAAC0), style = MaterialTheme.typography.labelSmall)
                    }
                    Surface(shape = CircleShape, color = if (session != null || useBluetooth) Color(0xFF173D32) else Panel2) {
                        Text(if (session != null || useBluetooth) "  ● LIVE  " else "  OFFLINE  ", Modifier.padding(9.dp), color = if (session != null || useBluetooth) Mint else Color.LightGray, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Spacer(Modifier.height(14.dp))
                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("TV CONNECTION", color = Blue, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Text(if (paired) "PAIRED" else "NOT PAIRED", color = if (paired) Mint else Color(0xFFFFC46B), style = MaterialTheme.typography.labelSmall)
                        }
                        Text(selected?.name ?: if (host.isNotBlank()) "Manual TV address" else "No TV selected", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(if (host.isNotBlank()) "$host · Android TV Remote v2" else status, color = Color(0xFFAFBBCB), style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(onClick = {
                                scope.launch {
                                    scanning = true; status = "Searching local network…"
                                    devices = TvDiscovery(context).discover()
                                    scanning = false
                                    if (devices.isNotEmpty()) {
                                        selected = devices.firstOrNull { it.name.contains("Haier", true) || it.name.contains("Matrix", true) } ?: devices.first()
                                        status = "Found ${devices.size} Android TV device(s)"
                                    } else status = "No TV found. Check same Wi-Fi and router isolation."
                                }
                            }, enabled = !scanning, modifier = Modifier.weight(1f)) { Text(if (scanning) "Scanning…" else "Find TV") }
                            OutlinedButton(onClick = {
                                if (host.isBlank()) { status = "Select a TV or enter its IP address"; return@OutlinedButton }
                                scope.launch {
                                    busy = true
                                    try {
                                        pairing?.close()
                                        pairing = TvRemoteProtocol.beginPairing(context, host)
                                        pairingCode = ""
                                        showCodeDialog = true
                                        status = "Pairing started. Enter the code shown on your TV."
                                    } catch (e: Throwable) { status = e.message ?: "Could not start pairing" }
                                    busy = false
                                }
                            }, enabled = !busy && session == null, modifier = Modifier.weight(1f)) { Text(if (busy) "Working…" else if (paired) "Pair again" else "Pair TV") }
                        }
                        devices.forEach { tv ->
                            TextButton(onClick = { selected = tv; status = "Selected ${tv.name}" }, modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(tv.name, color = if (selected == tv) Blue else Color.White)
                                    Text("${tv.host}:${tv.port}", color = Color.LightGray)
                                }
                            }
                        }
                        OutlinedTextField(
                            value = manualHost, onValueChange = { manualHost = it; if (it.isNotBlank()) selected = null }, modifier = Modifier.fillMaxWidth(),
                            label = { Text("Or enter TV IP address") }, singleLine = true,
                            placeholder = { Text("192.168.1.100") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(onClick = {
                                if (!paired) { status = "Pair with the TV first"; return@Button }
                                if (host.isBlank()) { status = "Select a TV or enter its IP address"; return@Button }
                                reconnectJob?.cancel(); reconnecting = false
                                connectWithRecovery(host)
                            }, enabled = !busy && session == null && paired, modifier = Modifier.weight(1f)) { Text(if (busy) "Connecting…" else "Connect") }
                            OutlinedButton(onClick = {
                                manualDisconnect = true
                                reconnectJob?.cancel(); reconnecting = false
                                session?.close(); session = null; status = "Disconnected manually"
                            }, enabled = session != null || reconnecting, modifier = Modifier.weight(1f)) { Text("Disconnect") }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(if (reconnecting) "AUTO-RECONNECT ACTIVE" else "Automatic reconnection", color = if (reconnecting) Mint else Color(0xFFB5C2D2), style = MaterialTheme.typography.labelSmall)
                            Switch(checked = autoReconnect, onCheckedChange = { autoReconnect = it }, enabled = true)
                        }
                        Text(status, color = Color(0xFFB5C2D2), style = MaterialTheme.typography.bodySmall)
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("REMOTE CONTROL", color = Color.LightGray, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Wi-Fi", color = if (!useBluetooth) Blue else Color.Gray, style = MaterialTheme.typography.labelSmall)
                        Switch(checked = useBluetooth, onCheckedChange = { useBluetooth = it }, enabled = true)
                        Text("BT", color = if (useBluetooth) Blue else Color.Gray, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Dpad(send = ::sendKey, enabled = session != null || (useBluetooth && btConnected))
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    RemoteButton("BACK", Modifier.weight(1f), session != null || (useBluetooth && btConnected)) { sendKey(4) }
                    RemoteButton("HOME", Modifier.weight(1f), session != null || (useBluetooth && btConnected)) { sendKey(3) }
                    RemoteButton("MENU", Modifier.weight(1f), session != null || (useBluetooth && btConnected)) { sendKey(82) }
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    RemoteButton("VOL −", Modifier.weight(1f), session != null || (useBluetooth && btConnected)) { sendKey(25) }
                    RemoteButton("MUTE", Modifier.weight(1f), session != null || (useBluetooth && btConnected)) { sendKey(164) }
                    RemoteButton("VOL +", Modifier.weight(1f), session != null || (useBluetooth && btConnected)) { sendKey(24) }
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    RemoteButton("⏮", Modifier.weight(1f), session != null) { sendKey(89) }
                    RemoteButton("⏯", Modifier.weight(1f), session != null) { sendKey(85) }
                    RemoteButton("⏭", Modifier.weight(1f), session != null) { sendKey(90) }
                    RemoteButton("POWER", Modifier.weight(1f), session != null) { sendKey(26) }
                }
                Spacer(Modifier.height(12.dp))
                Text("TOUCHPAD", color = Color.LightGray, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Start))
                Touchpad(enabled = session != null, send = ::sendKey)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = typedText, onValueChange = { typedText = it }, modifier = Modifier.weight(1f),
                        label = { Text("Type to TV") }, singleLine = true, enabled = session?.supportsText == true
                    )
                    Button(onClick = ::sendTextNow, enabled = session?.supportsText == true && typedText.isNotEmpty()) { Text("SEND") }
                }
                VoiceHoldButton(
                    session = session,
                    enabled = session?.supportsVoice == true,
                    onPermissionNeeded = { microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onStatus = { status = it }
                )
                Text("Press and hold to speak to your TV's voice search. Release to send.", color = Color(0xFF9BAAC0), style = MaterialTheme.typography.labelSmall)
                RemoteButton("OPEN YOUTUBE", Modifier.fillMaxWidth(), session?.supportsAppLinks == true) { launchApp("vnd.youtube://") }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(rustVersion ?: "Rust native core not built", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                    Text("v0.4.0 · Local network only", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(bluetoothStatus, color = Color(0xFF9BAAC0), style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        val needed = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
                        val missing = needed.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                        if (missing.isNotEmpty()) bluetoothPermissionLauncher.launch(missing.toTypedArray())
                        else {
                            bluetooth = BluetoothHidRemote(context) { msg -> bluetoothStatus = msg }
                            bluetooth?.start()
                        }
                    }) { Text("Enable BT HID") }
                }
            }
        }
    }

    if (showCodeDialog) {
        AlertDialog(
            onDismissRequest = { pairing?.close(); pairing = null; showCodeDialog = false },
            title = { Text("Pair with Haier TV") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("A six-character hexadecimal code should now appear on your TV. Enter it below.")
                    OutlinedTextField(
                        value = pairingCode, onValueChange = { pairingCode = it.filter { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' }.take(6).uppercase() },
                        label = { Text("TV pairing code") }, placeholder = { Text("A1B2C3") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii)
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = pairingCode.length == 6 && !busy, onClick = {
                    val activePairing = pairing ?: return@TextButton
                    scope.launch {
                        busy = true
                        try {
                            activePairing.finish(pairingCode)
                            paired = true; showCodeDialog = false; pairing = null
                            status = "Pairing successful. Tap Connect."
                        } catch (e: Throwable) { status = e.message ?: "Pairing failed" }
                        busy = false
                    }
                }) { Text(if (busy) "Verifying…" else "Verify & pair") }
            },
            dismissButton = { TextButton(onClick = { pairing?.close(); pairing = null; showCodeDialog = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun VoiceHoldButton(
    session: RemoteSession?,
    enabled: Boolean,
    onPermissionNeeded: () -> Unit,
    onStatus: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Box(
        modifier = Modifier.fillMaxWidth().height(54.dp)
            .background(if (enabled) Blue else Panel2, RoundedCornerShape(28.dp))
            .pointerInput(session, enabled) {
                detectTapGestures(onPress = {
                    val active = session
                    if (!enabled || active == null) return@detectTapGestures
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        onPermissionNeeded()
                        return@detectTapGestures
                    }
                    onStatus("Starting TV voice search…")
                    val streamJob = scope.launch(Dispatchers.IO) {
                        try {
                            VoiceStreamer.stream(active) { message -> scope.launch { onStatus(message) } }
                        } catch (error: Throwable) {
                            scope.launch { onStatus(error.message ?: "Voice search failed") }
                        }
                    }
                    tryAwaitRelease()
                    VoiceStreamer.stop()
                    streamJob.join()
                })
            },
        contentAlignment = Alignment.Center
    ) {
        Text("HOLD TO TALK", color = if (enabled) Ink else Color.LightGray, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Dpad(send: (Int) -> Unit, enabled: Boolean) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        PadButton("▲", enabled, Modifier.size(58.dp)) { send(19) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            PadButton("◀", enabled, Modifier.size(58.dp)) { send(21) }
            FilledTonalButton(
                onClick = { send(23) }, enabled = enabled, modifier = Modifier.size(78.dp), shape = CircleShape,
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = Blue, contentColor = Ink)
            ) { Text("OK", fontWeight = FontWeight.ExtraBold, style = MaterialTheme.typography.titleLarge) }
            PadButton("▶", enabled, Modifier.size(58.dp)) { send(22) }
        }
        PadButton("▼", enabled, Modifier.size(58.dp)) { send(20) }
    }
}

@Composable
private fun Touchpad(enabled: Boolean, send: (Int) -> Unit) {
    val threshold = with(LocalDensity.current) { 34.dp.toPx() }
    Box(
        Modifier.fillMaxWidth().height(104.dp)
            .background(Panel, RoundedCornerShape(16.dp))
            .clickable(enabled = enabled) { send(23) }
            .pointerInput(enabled, threshold) {
                var totalX = 0f
                var totalY = 0f
                detectDragGestures(
                    onDragStart = { totalX = 0f; totalY = 0f },
                    onDragEnd = { totalX = 0f; totalY = 0f },
                    onDragCancel = { totalX = 0f; totalY = 0f }
                ) { change, amount ->
                    change.consume()
                    totalX += amount.x
                    totalY += amount.y
                    if (kotlin.math.abs(totalX) >= threshold || kotlin.math.abs(totalY) >= threshold) {
                        if (kotlin.math.abs(totalX) > kotlin.math.abs(totalY)) send(if (totalX > 0) 22 else 21)
                        else send(if (totalY > 0) 20 else 19)
                        totalX = 0f; totalY = 0f
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text("Swipe to navigate  ·  Tap to select", color = if (enabled) Color(0xFFB9C8DA) else Color.Gray, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PadButton(label: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, modifier = modifier, shape = CircleShape,
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = Panel2, contentColor = Color.White)) {
        Text(label, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun RemoteButton(label: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, modifier = modifier.height(46.dp), shape = RoundedCornerShape(13.dp),
        contentPadding = PaddingValues(horizontal = 5.dp), colors = ButtonDefaults.filledTonalButtonColors(containerColor = Panel2, contentColor = Color.White)) {
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}
