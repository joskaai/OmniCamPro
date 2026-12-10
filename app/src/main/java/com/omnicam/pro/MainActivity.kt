package com.omnicam.pro

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import com.omnicam.pro.camera.Camera2Manager
import com.omnicam.pro.data.SettingsRepository
import com.omnicam.pro.native.NativeEngine
import com.omnicam.pro.ui.KeyEventBus
import com.omnicam.pro.ui.OmniCamTheme
import com.omnicam.pro.ui.ViewfinderScreen

class MainActivity : ComponentActivity() {

    private lateinit var cameraManager: Camera2Manager
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var nativeEngine: NativeEngine

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* El visor reintenta la apertura al volver; sin permiso no hay cámara. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        nativeEngine = NativeEngine(this)
        settingsRepo = SettingsRepository(this)
        cameraManager = Camera2Manager(this, nativeEngine)

        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.READ_MEDIA_IMAGES)
        }
        if (needed.any {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }) {
            permissionLauncher.launch(needed.toTypedArray())
        }

        setContent {
            OmniCamTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    ViewfinderScreen(
                        cameraManager = cameraManager,
                        settingsRepo = settingsRepo,
                        nativeAvailable = nativeEngine.available
                    )
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val consumed = KeyEventBus.handler?.invoke(keyCode) == true
        return consumed || super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        cameraManager.shutdown()
        nativeEngine.close()
        super.onDestroy()
    }
}
