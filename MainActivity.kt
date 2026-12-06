package com.ridevoice.hd

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ridevoice.hd.service.IntercomService
import com.ridevoice.hd.service.IntercomUiState
import com.ridevoice.hd.ui.MainScreen

class MainActivity : ComponentActivity() {

    private var intercomService by mutableStateOf<IntercomService?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        startAndBindIntercomService()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            intercomService = (binder as IntercomService.LocalBinder).getService()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            intercomService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRequiredPermissions()

        setContent {
            val service = intercomService
            val state = service?.uiState?.collectAsState()?.value ?: IntercomUiState()

            MainScreen(
                state = state,
                onCreateOrJoinRoom = { code ->
                    service?.joinOrCreateRoom(code, DEFAULT_SIGNALING_URL)
                },
                onLeaveRoom = { service?.leaveRoom() },
                onEnrollVoice = { service?.enrollVoice { } },
                onTriggerModeChanged = { mode -> service?.setTriggerMode(mode) },
                onSilenceDelayChanged = { ms -> service?.setSilenceDelayMs(ms) },
                onManualToggleTalk = { service?.toggleManualTalk() }
            )
        }
    }

    companion object {
        private const val DEFAULT_SIGNALING_URL =
            "wss://ais-dev-vfzj72lcfamch5fo57e3w6-685021222447.asia-east1.run.app/ws"
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startAndBindIntercomService() {
        val intent = Intent(this, IntercomService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        runCatching { unbindService(connection) }
        super.onDestroy()
    }
}