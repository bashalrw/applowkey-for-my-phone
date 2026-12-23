package com.wifimapper.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import com.wifimapper.app.ui.permissions.PermissionGate
import com.wifimapper.app.ui.screens.MappingScreen
import com.wifimapper.app.ui.viewmodel.FloorPlanViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: FloorPlanViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PermissionGate {
                    MappingScreen(viewModel = viewModel)
                }
            }
        }
    }
}
