package com.robolink

import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.robolink.ui.AirScreen
import com.robolink.ui.GroundScreen
import com.robolink.ui.HomeScreen
import com.robolink.ui.RoboTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = Prefs(this)
        val usbLaunch = intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
        setContent {
            RoboTheme {
                var screen by rememberSaveable { mutableStateOf(if (usbLaunch) "air" else prefs.lastScreen) }
                LaunchedEffect(screen) { prefs.lastScreen = screen }
                BackHandler(enabled = screen != "home") { screen = "home" }
                when (screen) {
                    "air" -> AirScreen(onBack = { screen = "home" })
                    "ground" -> GroundScreen(viewModel(), onBack = { screen = "home" })
                    else -> HomeScreen(onAir = { screen = "air" }, onGround = { screen = "ground" })
                }
            }
        }
    }
}
