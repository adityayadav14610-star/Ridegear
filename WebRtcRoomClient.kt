package com.ridevoice.hd.rtc

import android.content.Context
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

enum class PeerConnectionState {
    DISCONNECTED,
    WAITING_FOR_RIDER,
    CONNECTING,
    CONNECTED
}

class WebRtcRoomClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onRemoteVoiceActivity: () -> Unit
) {
    private val httpClient = OkHttpClient()
    private val _connectionState = MutableStateFlow(PeerConnectionState.DISCONNECTED)
    val connectionState: StateFlow<PeerConnectionState> = _connectionState.asStateFlow()

    private var factory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peerConnection: PeerConnection? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var remoteAudioTrack: AudioTrack? = null
    private var webSocket: WebSocket? = null
    private var inboundStatsJob: Job? = null

    fun connectToRoom(roomCode: String, signalingServerUrl: String) {
        disconnect()
        _connectionState.value = PeerConnectionState.WAITING_FOR_RIDER
        initWebRtcFactory()

        val request = Request.Builder()
            .url("$signalingServerUrl?room=$roomCode")
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                handleSignalingMessage(JSONObject(text))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "Signaling error: ${t.message}")
                _connectionState.value = PeerConnectionState.DISCONNECTED
            }
        })
    }

    fun setTransmissionEnabled(enabled: Boolean) {
        // Keep mic muted & AudioDeviceModule quiet during A2DP idle so Android stays in HD stereo
        localAudioTrack?.setEnabled(enabled)
        audioDeviceModule?.setMicrophoneMute(!enabled)
        remoteAudioTrack?.setEnabled(enabled)
    }

    private fun initWebRtcFactory() {
        if (factory != null) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(context)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        adm.setMicrophoneMute(true)
        audioDeviceModule = adm

        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
    }

    private fun createPeerConnection() {
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        peerConnection = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                sendSignal(JSONObject().apply {
                    put("type", "ice")
                    put("sdpMid", candidate.sdpMid)
                    put("sdpMLineIndex", candidate.sdpMLineIndex)
                    put("candidate", candidate.sdp)
                })
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                if (newState == PeerConnection.IceConnectionState.CONNECTED) {
                    _connectionState.value = PeerConnectionState.CONNECTED
                    startInboundAudioMonitor()
                } else if (newState == PeerConnection.IceConnectionState.DISCONNECTED ||
                    newState == PeerConnection.IceConnectionState.FAILED
                ) {
                    _connectionState.value = PeerConnectionState.WAITING_FOR_RIDER
                }
            }

            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
                val track = receiver.track()
                if (track is AudioTrack) {
                    remoteAudioTrack = track
                    track.setEnabled(false) // Wait until AudioRouterManager opens SCO/A2DP pause
                }
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(g: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        })

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }

        localAudioSource = factory?.createAudioSource(audioConstraints)
        localAudioTrack = factory?.createAudioTrack("RIDEVOICE_AUDIO", localAudioSource)?.apply {
            setEnabled(false)
            peerConnection?.addTrack(this, listOf("ridevoice_stream"))
        }
    }

    private fun handleSignalingMessage(json: JSONObject) {
        when (json.optString("type")) {
            "peer_joined" -> {
                val isInitiator = json.optBoolean("initiator", false)
                createPeerConnection()
                if (isInitiator) {
                    _connectionState.value = PeerConnectionState.CONNECTING
                    createAndSendOffer()
                }
            }
            "offer" -> {
                if (peerConnection == null) createPeerConnection()
                val sdp = SessionDescription(SessionDescription.Type.OFFER, json.getString("sdp"))
                peerConnection?.setRemoteDescription(SimpleSdpObserver(), sdp)
                createAndSendAnswer()
            }
            "answer" -> {
                val sdp = SessionDescription(SessionDescription.Type.ANSWER, json.getString("sdp"))
                peerConnection?.setRemoteDescription(SimpleSdpObserver(), sdp)
            }
            "ice" -> {
                val candidate = IceCandidate(
                    json.getString("sdpMid"),
                    json.getInt("sdpMLineIndex"),
                    json.getString("candidate")
                )
                peerConnection?.addIceCandidate(candidate)
            }
        }
    }

    private fun createAndSendOffer() {
        peerConnection?.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                peerConnection?.setLocalDescription(SimpleSdpObserver(), desc)
                sendSignal(JSONObject().apply {
                    put("type", "offer")
                    put("sdp", desc.description)
                })
            }
        }, MediaConstraints())
    }

    private fun createAndSendAnswer() {
        peerConnection?.createAnswer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                peerConnection?.setLocalDescription(SimpleSdpObserver(), desc)
                sendSignal(JSONObject().apply {
                    put("type", "answer")
                    put("sdp", desc.description)
                })
            }
        }, MediaConstraints())
    }

    private fun startInboundAudioMonitor() {
        inboundStatsJob?.cancel()
        inboundStatsJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                peerConnection?.getStats { report ->
                    report.statsMap.values.forEach { stat ->
                        if (stat.type == "inbound-rtp" && stat.members["kind"] == "audio") {
                            val level = (stat.members["audioLevel"] as? Number)?.toDouble() ?: 0.0
                            if (level > 0.025) {
                                onRemoteVoiceActivity()
                            }
                        }
                    }
                }
                delay(120L)
            }
        }
    }

    private fun sendSignal(payload: JSONObject) {
        webSocket?.send(payload.toString())
    }

    fun disconnect() {
        inboundStatsJob?.cancel()
        webSocket?.close(1000, "Rider left room")
        webSocket = null
        peerConnection?.close()
        peerConnection = null
        localAudioSource?.dispose()
        localAudioSource = null
        _connectionState.value = PeerConnectionState.DISCONNECTED
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(err: String?) {}
        override fun onSetFailure(err: String?) {}
    }

    companion object {
        private const val TAG = "WebRtcRoomClient"
    }
}