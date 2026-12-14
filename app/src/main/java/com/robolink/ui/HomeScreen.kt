package com.robolink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.robolink.appVersionLabel
import com.robolink.localIps

@Composable
fun HomeScreen(onAir: () -> Unit, onGround: () -> Unit) {
    val ips = remember { localIps() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("RoboLink", style = MaterialTheme.typography.headlineLarge)
            Text(appVersionLabel(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("מחשב נלווה לרחפן / רובוט קרקעי: וידאו, מיקום וטלמטריה מבקר ArduPilot / PX4.")
            Button(onClick = onAir, modifier = Modifier.fillMaxWidth().height(72.dp)) {
                Text("מצב רובוט – הטלפון שעל הכלי", style = MaterialTheme.typography.titleMedium)
            }
            OutlinedButton(onClick = onGround, modifier = Modifier.fillMaxWidth().height(72.dp)) {
                Text("מצב תחנת קרקע – שליטה וצפייה", style = MaterialTheme.typography.titleMedium)
            }
            Text("כתובות ה-IP של הטלפון הזה:", style = MaterialTheme.typography.titleSmall)
            if (ips.isEmpty()) Text("אין חיבור רשת")
            ips.forEach { Text(it) }
            Text(
                "בטלפון של תחנת הקרקע: היכנס למצב קרקע. בטלפון שעל הכלי: הזן את כתובת ה-IP של טלפון הקרקע והתחל שידור.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
