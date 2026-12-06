package com.ridevoice.hd.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.session.MediaSessionCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.ridevoice.hd.MainActivity
import com.ridevoice.hd.R
import com.ridevoice.hd.audio.AudioRouteState
import com.ridevoice.hd.audio.AudioRouterManager
import com.ridevoice.hd.audio.DetectorMetrics
import com.ridevoice.hd.audio.VoicePatternDetector
import com.ridevoice.hd.audio.VoiceProfile
import com.ridevoice.hd.rtc.PeerConnectionState
import com.ridevoice.hd.rtc.WebRtcRoomClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class TriggerMode {
    AUTO_VOICE_HD,   // Mode A: Phone/Collar mic listens silently while helmet stays A2DP HD
    HELMET_BUTTON    // Mode B: 100% A2DP HD until rider taps helmet AVRCP button
}

data class IntercomUiState(
    val roomCode: String = "",
    val peerState: PeerConnectionState = PeerConnectionState.DISCONNECTED,
    val routeState: AudioRouteState = AudioRouteState.IDLE_A2DP_HD,
    val triggerMode: TriggerMode = TriggerMode.AUTO_VOICE_HD,
    val silenceDelayMs: Long = 2500L,
    val hangoverRemainingMs: Long = 0L,
    val headsetName: String? = null,
    val voiceProfile: VoiceProfile? = null,
    val isEnrolling: Boolean = false,
    val enrollmentProgress: Float = 0f,
    val detectorMetrics: DetectorMetrics = DetectorMetrics()
)

class IntercomService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): IntercomService = this@IntercomService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var audioRouter: AudioRouterManager
    private lateinit var voiceDetector: VoicePatternDetector
    private lateinit var rtcClient: WebRtcRoomClient

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSessionCompat? = null

    private val _triggerMode = MutableStateFlow(TriggerMode.AUTO_VOICE_HD)
    private val _roomCode = MutableStateFlow("")

    val uiState: StateFlow<IntercomUiState> by lazy {
        combine<Any?, IntercomUiState>(
            _roomCode,
            rtcClient.connectionState,
            audioRouter.routeState,
            _triggerMode,
            audioRouter.silenceDelayMs,
            audioRouter.hangoverRemainingMs,
            audioRouter.connectedHeadsetName,
            voiceDetector.profile,
            voiceDetector.isEnrolling,
            voiceDetector.enrollmentProgress,
            voiceDetector.metrics
        ) { arr ->
            @Suppress("UNCHECKED_CAST")
            IntercomUiState(
                roomCode = arr[0] as String,
                peerState = arr[1] as PeerConnectionState,
                routeState = arr[2] as AudioRouteState,
                triggerMode = arr[3] as TriggerMode,
                silenceDelayMs = arr[4] as Long,
                hangoverRemainingMs = arr[5] as Long,
                headsetName = arr[6] as String?,
                voiceProfile = arr[7] as VoiceProfile?,
                isEnrolling = arr[8] as Boolean,
                enrollmentProgress = arr[9] as Float,
                detectorMetrics = arr[10] as DetectorMetrics
            )
        }.stateIn(serviceScope, SharingStarted.Eagerly, IntercomUiState())
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquirePocketWakeLock()
        setupMediaSessionForHelmetButton()

        rtcClient = WebRtcRoomClient(
            context = applicationContext,
            scope = serviceScope,
            onRemoteVoiceActivity = {
                // Partner started speaking -> pause local music & route to helmet SCO
                audioRouter.onVoiceActivityHeartbeat()
            }
        )

        audioRouter = AudioRouterManager(
            context = applicationContext,
            scope = serviceScope,
            onChannelStateChanged = { isOpen ->
                rtcClient.setTransmissionEnabled(isOpen)
                updateNotification(isOpen)
            }
        )
        audioRouter.initialize()

        voiceDetector = VoicePatternDetector(
            context = applicationContext,
            scope = serviceScope,
            onVerifiedSpeech = {
                if (_triggerMode.value == TriggerMode.AUTO_VOICE_HD &&
                    rtcClient.connectionState.value == PeerConnectionState.CONNECTED
                ) {
                    audioRouter.onVoiceActivityHeartbeat()
                }
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_TALK -> audioRouter.toggleManualVoiceChannel()
            ACTION_DISCONNECT -> leaveRoomAndStop()
        }
        val notification = buildNotification(isVoiceOpen = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    fun joinOrCreateRoom(code: String, signalingUrl: String) {
        val clean = code.filter { it.isDigit() }.take(4)
        if (clean.length != 4) return
        _roomCode.value = clean
        rtcClient.connectToRoom(clean, signalingUrl)
        if (_triggerMode.value == TriggerMode.AUTO_VOICE_HD) {
            voiceDetector.startMonitoring()
        }
    }

    fun leaveRoom() {
        voiceDetector.stopMonitoring()
        audioRouter.releaseToHdA2dpImmediate()
        rtcClient.disconnect()
        _roomCode.value = ""
    }

    fun setTriggerMode(mode: TriggerMode) {
        _triggerMode.value = mode
        if (mode == TriggerMode.AUTO_VOICE_HD &&
            rtcClient.connectionState.value != PeerConnectionState.DISCONNECTED
        ) {
            voiceDetector.startMonitoring()
        } else {
            voiceDetector.stopMonitoring()
        }
    }

    fun setSilenceDelayMs(delayMs: Long) {
        audioRouter.setSilenceDelayMs(delayMs)
    }

    fun toggleManualTalk() {
        audioRouter.toggleManualVoiceChannel()
    }

    fun enrollVoice(onDone: (Boolean) -> Unit) {
        voiceDetector.enrollVoice(durationMs = 4000L, onComplete = onDone)
    }

    private fun setupMediaSessionForHelmetButton() {
        mediaSession = MediaSessionCompat(this, "RideVoiceHelmetButton").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent?): Boolean {
                    val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (_triggerMode.value == TriggerMode.HELMET_BUTTON &&
                        event?.action == KeyEvent.ACTION_DOWN &&
                        (event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                            event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    ) {
                        audioRouter.toggleManualVoiceChannel()
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            isActive = true
        }
    }

    private fun acquirePocketWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideVoiceHD::IntercomLock").apply {
            acquire(6 * 60 * 60 * 1000L) // 6h safety cap
        }
    }

    private fun leaveRoomAndStop() {
        leaveRoom()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "RideVoice HD Active Ride",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps motorcycle intercom active with screen off"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(isVoiceOpen: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(isVoiceOpen))
    }

    private fun buildNotification(isVoiceOpen: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val toggleIntent = PendingIntent.getService(
            this, 1, Intent(this, IntercomService::class.java).apply { action = ACTION_TOGGLE_TALK },
            PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = PendingIntent.getService(
            this, 2, Intent(this, IntercomService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE
        )

        val status = if (isVoiceOpen) "Talking (BT SCO Active)" else "Listening in HD A2DP Mode"
        val roomLabel = _roomCode.value.ifEmpty { "Standby" }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RideVoice HD · Room $roomLabel")
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, if (isVoiceOpen) "Close Mic" else "Open Mic", toggleIntent)
            .addAction(0, "Leave", disconnectIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        serviceScope.cancel()
        voiceDetector.stopMonitoring()
        audioRouter.destroy()
        rtcClient.disconnect()
        mediaSession?.release()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "ridevoice_intercom_channel"
        private const val NOTIFICATION_ID = 4041
        private const val ACTION_TOGGLE_TALK = "com.ridevoice.hd.ACTION_TOGGLE_TALK"
        private const val ACTION_DISCONNECT = "com.ridevoice.hd.ACTION_DISCONNECT"
    }
}