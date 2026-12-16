package com.robolink.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import com.robolink.BuildConfig
import com.robolink.Prefs
import com.robolink.Updater
import com.robolink.air.AirService
import com.robolink.appVersionLabel
import com.robolink.localIps

private fun ignoresBatteryOptimizations(ctx: Context) =
    ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

/** Asks Android not to stop the app in the background (Doze / battery saver) during a flight. */
@SuppressLint("BatteryLife")
private fun requestBatteryExemption(ctx: Context) {
    try {
        ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
    } catch (_: Exception) {
        ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

@Composable
fun AirScreen() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val st by AirService.status.collectAsState()
    var host by remember { mutableStateOf(prefs.groundHost) }
    var port by remember { mutableStateOf(prefs.port.toString()) }
    var baud by remember { mutableStateOf(prefs.baud.toString()) }
    var height by remember { mutableIntStateOf(prefs.videoHeight) }
    var fps by remember { mutableIntStateOf(prefs.fps) }
    var bitrate by remember { mutableFloatStateOf(prefs.bitrateKbps.toFloat()) }
    var stab by remember { mutableStateOf(prefs.stabilization) }
    var linkKey by remember { mutableStateOf(prefs.linkKey) }
    var batteryOk by remember { mutableStateOf(ignoresBatteryOptimizations(ctx)) }
    LaunchedEffect(Unit) { while (true) { batteryOk = ignoresBatteryOptimizations(ctx); delay(1500) } }
    KeepScreenOn()

    val perms = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        AirService.start(ctx)
    }
    fun startAir() {
        prefs.groundHost = host.trim()
        port.toIntOrNull()?.let { prefs.port = it }
        baud.toIntOrNull()?.let { prefs.baud = it }
        prefs.videoHeight = height
        prefs.fps = fps
        prefs.bitrateKbps = bitrate.toInt()
        prefs.stabilization = stab
        prefs.linkKey = linkKey.trim()
        launcher.launch(perms)
    }
    val editable = !st.running

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("RoboLink", style = MaterialTheme.typography.headlineMedium)
            Text("הטלפון שעל הכלי: וידאו, מיקום וטלמטריה מבקר הטיסה לתחנת הקרקע במחשב.",
                style = MaterialTheme.typography.bodySmall)
            UpdateCard(flying = st.running)
            if (!batteryOk) {
                Text("אנדרואיד עלול לעצור את השידור ברקע כדי לחסוך סוללה. מומלץ לבטל את חיסכון הסוללה לאפליקציה.",
                    color = Orange)
                Button(onClick = { requestBatteryExemption(ctx) }, modifier = Modifier.fillMaxWidth()) {
                    Text("בטל חיסכון סוללה ל-RoboLink")
                }
            }

            if (st.running) {
                Button(
                    onClick = { AirService.stop(ctx) },
                    colors = ButtonDefaults.buttonColors(containerColor = Red),
                    modifier = Modifier.fillMaxWidth().height(60.dp),
                ) { Text("עצור שידור") }
                StatusRow("תחנת קרקע", st.ground + if (st.groundOk) " · מחובר" else " · אין תגובה", st.groundOk)
                StatusRow("בקר טיסה", st.fcText.ifEmpty { "—" }, st.fcConnected)
                StatusRow("MAVLink", "התקבל ${st.fcRxBytes / 1024} KB · נשלח ${st.fcTxBytes / 1024} KB", st.fcRxBytes > 0)
                StatusRow("וידאו", st.videoText, st.videoOn)
                StatusRow("GPS טלפון", st.gpsText, st.gpsFix)
                StatusRow("זיהוי עצמים (AI)", st.aiText.ifEmpty { "—" }, if (st.aiText.startsWith("פעיל")) true else null)
                StatusRow("נחיתה מדויקת", st.plandText.ifEmpty { "—" }, st.plandOk)
                StatusRow("סוללה / טמפ׳", "${st.battery}%% · %.1f°C".format(st.tempC), st.tempC < 45)
                if (st.recText.isNotEmpty()) StatusRow("הקלטה", st.recText, true)
                if (st.authOn || st.authRejected > 0) StatusRow("אימות קישור",
                    (if (st.authOn) "מפתח פעיל" else "ללא מפתח") +
                        if (st.authRejected > 0) " · ${st.authRejected} חבילות נדחו (מפתח שונה בתחנה?)" else "",
                    st.authRejected == 0L)
                if (st.error.isNotEmpty()) Text(st.error, color = Red)
                Text("השידור ממשיך גם כשהמסך כבוי. אפשר לנעול את הטלפון.", style = MaterialTheme.typography.bodySmall)
            } else {
                OutlinedTextField(host, { host = it }, label = { Text("כתובת IP של תחנת הקרקע") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(port, { port = it }, label = { Text("פורט UDP") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(baud, { baud = it }, label = { Text("Baud (USB-UART)") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                OutlinedTextField(linkKey, { linkKey = it }, label = { Text("מפתח קישור (לא חובה)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                    supportingText = { Text("אותה סיסמה כמו ב-gcs.py --key. מונע ממכשירים אחרים ברשת לשלוח פקודות.") })
                Text("רזולוציה")
                Segmented(listOf(480 to "480p", 720 to "720p", 1080 to "1080p"), height, editable) { height = it }
                Text("קצב פריימים")
                Segmented(listOf(30 to "30", 60 to "60"), fps, editable) { fps = it }
                Text("קצב נתונים: ${bitrate.toInt()} kbps")
                Slider(bitrate, { bitrate = (it / 250).toInt() * 250f }, valueRange = 500f..8000f, enabled = editable)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("ייצוב תמונה (EIS)", modifier = Modifier.weight(1f))
                    Switch(stab, { stab = it }, enabled = editable)
                }
                Button(onClick = ::startAir, modifier = Modifier.fillMaxWidth().height(60.dp)) { Text("התחל שידור") }
                Text("חבר את בקר הטיסה ב-USB-C (OTG). בפעם הראשונה יופיע חלון אישור USB.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("כתובות הטלפון הזה: " + localIps().joinToString("  "), style = MaterialTheme.typography.bodySmall)
            Text(appVersionLabel(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** New version from GitHub Releases: check, download, then Android's installer (the user confirms). */
@Composable
private fun UpdateCard(flying: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by Updater.state.collectAsState()
    var canInstall by remember { mutableStateOf(Updater.canInstall(ctx)) }
    LaunchedEffect(Unit) { if (Updater.state.value is Updater.State.Idle) Updater.check() }
    LaunchedEffect(Unit) { while (true) { canInstall = Updater.canInstall(ctx); delay(1500) } }
    val small = MaterialTheme.typography.bodySmall

    when (val s = state) {
        Updater.State.Idle -> {}
        Updater.State.Checking -> Text("בודק עדכונים…", style = small)
        Updater.State.UpToDate -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text("✓ הגרסה עדכנית", style = small, color = Green, modifier = Modifier.weight(1f))
            TextButton(onClick = { scope.launch { Updater.check() } }) { Text("בדוק שוב") }
        }
        is Updater.State.Available -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("גרסה חדשה זמינה: ${s.release.name} (מותקנת ${BuildConfig.VERSION_NAME})", color = Orange)
            if (flying) Text("ההתקנה תעצור את השידור – לא לעדכן בזמן טיסה", color = Red, style = small)
            Button(onClick = { scope.launch { Updater.download(ctx, s.release) } }, modifier = Modifier.fillMaxWidth()) {
                Text("הורד והתקן")
            }
        }
        is Updater.State.Downloading -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("מוריד ${s.release.name}… ${s.percent}%", style = small)
            LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth())
        }
        is Updater.State.Ready -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (flying) Text("ההתקנה תעצור את השידור – לא לעדכן בזמן טיסה", color = Red, style = small)
            if (!canInstall) {
                Text("יש לאשר ל-RoboLink להתקין אפליקציות (פעם אחת)", color = Orange)
                Button(onClick = { Updater.openInstallPermission(ctx) }, modifier = Modifier.fillMaxWidth()) {
                    Text("פתח הגדרות")
                }
            } else {
                Button(onClick = { Updater.install(ctx, s.file) }, modifier = Modifier.fillMaxWidth()) {
                    Text("התקן גרסה ${s.release.name}")
                }
            }
        }
        is Updater.State.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.message, style = small, color = Orange, modifier = Modifier.weight(1f))
            TextButton(onClick = { scope.launch { Updater.check() } }) { Text("נסה שוב") }
        }
    }
}
