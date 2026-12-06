package com.ridevoice.hd.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

enum class AudioRouteState {
    IDLE_A2DP_HD,       // Music playing in HD A2DP stereo; SCO fully released
    ACQUIRING_VOICE,    // Pausing music via AudioFocus + opening BT SCO / BLE Audio
    ACTIVE_VOICE_SCO,   // Intercom live; Spotify/YT Music paused
    RELEASING_TO_A2DP   // Closing SCO & abandoning AudioFocus to resume HD music
}

class AudioRouterManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onChannelStateChanged: (isOpen: Boolean) -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainExecutor = Executors.newSingleThreadExecutor()

    private val _routeState = MutableStateFlow(AudioRouteState.IDLE_A2DP_HD)
    val routeState: StateFlow<AudioRouteState> = _routeState.asStateFlow()

    private val _silenceDelayMs = MutableStateFlow(2500L)
    val silenceDelayMs: StateFlow<Long> = _silenceDelayMs.asStateFlow()

    private val _hangoverRemainingMs = MutableStateFlow(0L)
    val hangoverRemainingMs: StateFlow<Long> = _hangoverRemainingMs.asStateFlow()

    private val _connectedHeadsetName = MutableStateFlow<String?>("No BT Headset")
    val connectedHeadsetName: StateFlow<String?> = _connectedHeadsetName.asStateFlow()

    private var focusRequest: AudioFocusRequest? = null
    private var silenceJob: Job? = null
    private var isManualOverrideOpen = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        Log.d(TAG, "AudioFocus changed: $focusChange")
    }

    private val legacyScoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR
            )
            when (state) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    if (_routeState.value == AudioRouteState.ACQUIRING_VOICE) {
                        _routeState.value = AudioRouteState.ACTIVE_VOICE_SCO
                        onChannelStateChanged(true)
                    }
                }
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    if (_routeState.value == AudioRouteState.RELEASING_TO_A2DP) {
                        finishReleaseToA2dp()
                    }
                }
            }
        }
    }

    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    fun initialize() {
        refreshConnectedHeadsetLabel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                Log.d(TAG, "Communication device changed -> ${device?.productName} type=${device?.type}")
                if (device != null && isBluetoothVoiceDevice(device) &&
                    _routeState.value == AudioRouteState.ACQUIRING_VOICE
                ) {
                    _routeState.value = AudioRouteState.ACTIVE_VOICE_SCO
                    onChannelStateChanged(true)
                }
            }
            commDeviceListener = listener
            audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)
        } else {
            context.registerReceiver(
                legacyScoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            )
        }
        // Guarantee clean A2DP idle state at startup
        releaseToHdA2dpImmediate()
    }

    fun setSilenceDelayMs(delayMs: Long) {
        _silenceDelayMs.value = delayMs.coerceIn(1000L, 5000L)
    }

    /**
     * Called continuously by VoicePatternDetector (local verified speech)
     * or WebRtcRoomClient (incoming audio from riding partner).
     */
    fun onVoiceActivityHeartbeat() {
        refreshSilenceHangoverTimer()
        if (_routeState.value == AudioRouteState.IDLE_A2DP_HD ||
            _routeState.value == AudioRouteState.RELEASING_TO_A2DP
        ) {
            acquireVoiceChannel()
        }
    }

    /**
     * Used by Mode B (Helmet Button Toggle Fallback) or manual glove PTT toggle.
     */
    fun toggleManualVoiceChannel() {
        isManualOverrideOpen = !isManualOverrideOpen
        if (isManualOverrideOpen) {
            silenceJob?.cancel()
            _hangoverRemainingMs.value = 0L
            acquireVoiceChannel()
        } else {
            releaseVoiceChannelToA2dp()
        }
    }

    fun acquireVoiceChannel() {
        if (_routeState.value == AudioRouteState.ACTIVE_VOICE_SCO ||
            _routeState.value == AudioRouteState.ACQUIRING_VOICE
        ) {
            return
        }

        _routeState.value = AudioRouteState.ACQUIRING_VOICE

        // Step 1: Pause Spotify / YouTube Music cleanly using TRANSIENT_EXCLUSIVE
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()

        focusRequest = request
        val focusResult = audioManager.requestAudioFocus(request)
        Log.d(TAG, "Requested AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE result=$focusResult")

        // Step 2: Switch Android AudioManager into communication mode & open BT SCO / BLE Audio
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        val routedToBt = routeToBluetoothCommunicationDevice()
        if (!routedToBt) {
            // No Bluetooth helmet connected (e.g. wired earbuds/speaker fallback)
            _routeState.value = AudioRouteState.ACTIVE_VOICE_SCO
            onChannelStateChanged(true)
        }
    }

    private fun routeToBluetoothCommunicationDevice(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices
            val targetDevice = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

            return if (targetDevice != null) {
                _connectedHeadsetName.value = targetDevice.productName?.toString() ?: "BT Helmet"
                val success = audioManager.setCommunicationDevice(targetDevice)
                Log.d(TAG, "API 31+ setCommunicationDevice(${targetDevice.productName})=$success")
                // Some devices don't fire callback immediately if already active
                if (success && audioManager.communicationDevice?.id == targetDevice.id) {
                    _routeState.value = AudioRouteState.ACTIVE_VOICE_SCO
                    onChannelStateChanged(true)
                }
                success
            } else {
                false
            }
        } else {
            @Suppress("DEPRECATION")
            return if (audioManager.isBluetoothScoAvailableOffCall) {
                audioManager.isBluetoothScoOn = true
                audioManager.startBluetoothSco()
                true
            } else {
                false
            }
        }
    }

    private fun refreshSilenceHangoverTimer() {
        if (isManualOverrideOpen) return
        silenceJob?.cancel()
        silenceJob = scope.launch(Dispatchers.Default) {
            val totalDelay = _silenceDelayMs.value
            val stepMs = 100L
            var remaining = totalDelay
            while (remaining > 0L) {
                _hangoverRemainingMs.value = remaining
                delay(stepMs)
                remaining -= stepMs
            }
            _hangoverRemainingMs.value = 0L
            releaseVoiceChannelToA2dp()
        }
    }

    fun releaseVoiceChannelToA2dp() {
        if (_routeState.value == AudioRouteState.IDLE_A2DP_HD) return
        _routeState.value = AudioRouteState.RELEASING_TO_A2DP
        onChannelStateChanged(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
            finishReleaseToA2dp()
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
            // Fallback guard if SCO_AUDIO_STATE_DISCONNECTED is delayed
            scope.launch {
                delay(250L)
                if (_routeState.value == AudioRouteState.RELEASING_TO_A2DP) {
                    finishReleaseToA2dp()
                }
            }
        }
    }

    private fun finishReleaseToA2dp() {
        audioManager.mode = AudioManager.MODE_NORMAL
        focusRequest?.let { req ->
            audioManager.abandonAudioFocusRequest(req)
            Log.d(TAG, "Abandoned AudioFocus -> Background music resumes in HD A2DP Stereo")
        }
        focusRequest = null
        _routeState.value = AudioRouteState.IDLE_A2DP_HD
    }

    fun releaseToHdA2dpImmediate() {
        silenceJob?.cancel()
        isManualOverrideOpen = false
        _hangoverRemainingMs.value = 0L
        onChannelStateChanged(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
        }
        finishReleaseToA2dp()
    }

    fun refreshConnectedHeadsetLabel() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btA2dp = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        _connectedHeadsetName.value = btA2dp?.productName?.toString() ?: "No BT Helmet"
    }

    private fun isBluetoothVoiceDevice(device: AudioDeviceInfo): Boolean {
        return device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    fun destroy() {
        releaseToHdA2dpImmediate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            commDeviceListener?.let { audioManager.removeOnCommunicationDeviceChangedListener(it) }
        } else {
            runCatching { context.unregisterReceiver(legacyScoReceiver) }
        }
    }

    companion object {
        private const val TAG = "AudioRouterManager"
    }
}