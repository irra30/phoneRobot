package com.robolink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.robolink.ui.AirScreen
import com.robolink.ui.RoboTheme

/** The app has one screen: robot mode. The ground station runs on a computer (ground-station/). */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { RoboTheme { AirScreen() } }
    }
}
