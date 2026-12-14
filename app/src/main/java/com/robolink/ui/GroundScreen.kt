package com.robolink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.robolink.ground.GroundUi
import com.robolink.ground.GroundViewModel
import com.robolink.localIps
import com.robolink.mavlink.FlightModes
import com.robolink.mavlink.VehicleClass

private val Panel = Color(0x99000000)

@Composable
fun GroundScreen(vm: GroundViewModel, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.start() }
    LandscapeFullscreen()
    KeepScreenOn()
    val ui by vm.ui.collectAsState()
    var videoMain by rememberSaveable { mutableStateOf(true) }
    var follow by rememberSaveable { mutableStateOf(true) }
    var rotation by remember { mutableIntStateOf(vm.prefs.rotation) }
    var showSettings by remember { mutableStateOf(false) }
    var confirmArm by remember { mutableStateOf<Boolean?>(null) }
    var modeMenu by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val full = Modifier.fillMaxSize()
        val mini = Modifier.align(Alignment.BottomEnd).padding(10.dp).size(260.dp, 146.dp)
            .border(1.dp, Color.White.copy(alpha = 0.7f))

        VideoView(vm::setVideoSurface, ui.videoW, ui.videoH, rotation,
            Modifier.zIndex(if (videoMain) 0f else 2f).then(if (videoMain) full else mini))
        MapPanel(ui, vm.track, follow,
            Modifier.zIndex(if (videoMain) 2f else 0f).then(if (videoMain) mini else full))

        // swap + follow buttons over the mini panel
        Box(Modifier.align(Alignment.BottomEnd).padding(10.dp).size(260.dp, 146.dp).zIndex(3f)) {
            Row(Modifier.align(Alignment.TopStart).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                HudButton("⇄", Color(0xCC333333)) { videoMain = !videoMain }
                HudButton(if (follow) "עקוב ✓" else "עקוב", Color(0xCC333333)) { follow = !follow }
            }
        }

        if (!ui.linkOk) {
            Text(
                "ממתין לרובוט… פורט ${vm.prefs.port}\n${localIps().joinToString("\n")}",
                color = Color.White, modifier = Modifier.align(Alignment.Center).zIndex(1f),
            )
        }

        TopBar(ui, Modifier.align(Alignment.TopCenter).zIndex(4f), onSettings = { showSettings = true }, onBack = onBack)

        // Left: attitude + numbers
        Column(
            Modifier.align(Alignment.CenterStart).padding(start = 12.dp, top = 40.dp).zIndex(4f)
                .background(Panel, RoundedCornerShape(10.dp)).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AttitudeIndicator(ui.v.rollDeg, ui.v.pitchDeg)
            val v = ui.v
            Hud("ALT %.1f m".format(v.altRel))
            Hud("GS %.1f m/s".format(v.groundSpeed))
            Hud("VS %+.1f m/s".format(v.climb))
            Hud("HDG %03d°".format(v.heading))
            Hud("THR %d%%".format(v.throttle))
        }

        // Right: commands
        Column(
            Modifier.align(Alignment.TopEnd).padding(top = 52.dp, end = 12.dp).zIndex(4f).width(150.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HudButton(if (ui.v.armed) "DISARM" else "ARM", if (ui.v.armed) Red else Color(0xCC1B5E20), Modifier.fillMaxWidth()) {
                confirmArm = !ui.v.armed
            }
            Box {
                HudButton("${ui.v.modeName} ▾", Color(0xCC0D47A1), Modifier.fillMaxWidth()) { modeMenu = true }
                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    FlightModes.quick(ui.v).forEach { m ->
                        DropdownMenuItem(text = { Text(m.name) }, onClick = { vm.setMode(m); modeMenu = false })
                    }
                }
            }
            HudButton("RTL – חזור הביתה", Color(0xCCE65100), Modifier.fillMaxWidth()) { vm.rtl() }
            val holdLabel = if (ui.v.vehicleClass == VehicleClass.ROVER) "HOLD – עצור" else "LAND – נחת"
            HudButton(holdLabel, Color(0xCC4A148C), Modifier.fillMaxWidth()) { vm.holdOrLand() }
        }

        // Bottom-left: messages
        Column(Modifier.align(Alignment.BottomStart).padding(12.dp).zIndex(4f).widthIn(max = 420.dp)) {
            ui.messages.forEach {
                Text(
                    it.text, fontSize = 13.sp,
                    color = when { it.severity <= 3 -> Red; it.severity == 4 -> Orange; else -> Color.White },
                    modifier = Modifier.background(Panel).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }

    confirmArm?.let { arm ->
        AlertDialog(
            onDismissRequest = { confirmArm = null },
            title = { Text(if (arm) "לחמש מנועים?" else "לנטרל מנועים?") },
            text = { Text(if (arm) "ודא שהאזור סביב הכלי פנוי." else "ניטרול באוויר יפיל רחפן. הבקר ידחה ניטרול בטיסה.") },
            confirmButton = { TextButton(onClick = { vm.arm(arm); confirmArm = null }) { Text(if (arm) "ARM" else "DISARM") } },
            dismissButton = { TextButton(onClick = { confirmArm = null }) { Text("ביטול") } },
        )
    }

    if (showSettings) {
        var port by remember { mutableStateOf(vm.prefs.port.toString()) }
        var rot by remember { mutableIntStateOf(rotation) }
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("הגדרות תחנת קרקע") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(port, { port = it }, label = { Text("פורט האזנה UDP") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Text("סיבוב וידאו")
                    Segmented(listOf(0 to "0°", 90 to "90°", 180 to "180°", 270 to "270°"), rot) { rot = it }
                    Text("כתובות: " + localIps().joinToString("  "), fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    rotation = rot
                    vm.prefs.rotation = rot
                    val p = port.toIntOrNull()
                    if (p != null && p != vm.prefs.port) { vm.prefs.port = p; vm.restart() }
                    showSettings = false
                }) { Text("שמור") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("ביטול") } },
        )
    }
}

@Composable
private fun TopBar(ui: GroundUi, modifier: Modifier, onSettings: () -> Unit, onBack: () -> Unit) {
    val v = ui.v
    val p = ui.phone
    Row(
        modifier.fillMaxWidth().background(Panel).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Chip(if (ui.linkOk) "LINK ${ui.rttMs}ms ${ui.rxKbps}kbps" else "NO LINK", if (ui.linkOk) Green else Red)
        Chip(if (ui.fcAlive) v.modeName else "NO FC", if (ui.fcAlive) Color.White else Red)
        if (ui.fcAlive) Chip(if (v.armed) "ARMED" else "DISARMED", if (v.armed) Red else Green)
        Chip(
            "BAT %.1fV%s".format(v.batteryV, if (v.batteryPct >= 0) " ${v.batteryPct}%" else ""),
            if (v.batteryPct in 0..20) Red else Color.White,
        )
        Chip("GPS ${v.gpsFixName} ×${v.sats}", if (v.gpsFix >= 3) Green else Orange)
        if (p != null) {
            Chip("PHONE ${p.battery}%% %.0f°C".format(p.tempC), if (p.tempC > 45 || p.thermal >= 3) Red else Color.White)
            Chip("VID ${ui.videoFps}fps", if (ui.videoFps > 5) Color.White else Orange)
        }
        Box(Modifier.weight(1f))
        HudButton("⚙", Color.Transparent, onClick = onSettings)
        HudButton("✕", Color.Transparent, onClick = onBack)
    }
}

@Composable
private fun Chip(text: String, color: Color) =
    Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Bold)

@Composable
private fun Hud(text: String) = Text(text, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)

@Composable
fun HudButton(text: String, bg: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.background(bg, RoundedCornerShape(8.dp)).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
}
