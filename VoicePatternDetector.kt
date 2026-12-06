package com.ridevoice.hd.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceProfile(
    val fundamentalHz: Float,
    val spectralEnvelope: FloatArray // 8 normalized sub-band log energies (300Hz - 3400Hz)
)

data class DetectorMetrics(
    val levelDbfs: Float = -60f,
    val noiseFloorDbfs: Float = -50f,
    val speechBandRatio: Float = 0f,
    val estimatedPitchHz: Float = 0f,
    val patternMatchScore: Float = 0f,
    val isVoiceVerified: Boolean = false
)

class VoicePatternDetector(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onVerifiedSpeech: () -> Unit
) {
    private val prefs = context.getSharedPreferences("ridevoice_profile", Context.MODE_PRIVATE)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _profile = MutableStateFlow<VoiceProfile?>(loadSavedProfile())
    val profile: StateFlow<VoiceProfile?> = _profile.asStateFlow()

    private val _isEnrolling = MutableStateFlow(false)
    val isEnrolling: StateFlow<Boolean> = _isEnrolling.asStateFlow()

    private val _enrollmentProgress = MutableStateFlow(0f)
    val enrollmentProgress: StateFlow<Float> = _enrollmentProgress.asStateFlow()

    private val _metrics = MutableStateFlow(DetectorMetrics())
    val metrics: StateFlow<DetectorMetrics> = _metrics.asStateFlow()

    private var captureJob: Job? = null
    private var adaptiveNoiseFloorDb = -48f
    private var consecutiveSpeechFrames = 0

    // 2nd-order Butterworth High-Pass Filter (fc = 180 Hz @ 16000 Hz)
    // Removes wind buffeting & motorcycle exhaust rumble before VAD energy calculation
    private val hpf = BiquadHighPass(cutoffHz = 180.0, sampleRate = SAMPLE_RATE.toDouble())

    @SuppressLint("MissingPermission")
    fun startMonitoring() {
        if (captureJob?.isActive == true) return
        captureJob = scope.launch(Dispatchers.Default) {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SIZE * 4)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )

            // CRITICAL: Force capture on Wired Collar Mic or Phone Internal Mic.
            // Never select TYPE_BLUETOOTH_SCO here, otherwise BT leaves HD A2DP mode!
            selectNonBluetoothMic(recorder)

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                return@launch
            }

            val pcm = ShortArray(FRAME_SIZE)
            val floatFrame = FloatArray(FRAME_SIZE)
            recorder.startRecording()

            try {
                while (isActive) {
                    val read = recorder.read(pcm, 0, FRAME_SIZE)
                    if (read == FRAME_SIZE) {
                        processFrame(pcm, floatFrame)
                    }
                }
            } finally {
                runCatching {
                    recorder.stop()
                    recorder.release()
                }
            }
        }
    }

    fun stopMonitoring() {
        captureJob?.cancel()
        captureJob = null
        consecutiveSpeechFrames = 0
        _metrics.value = DetectorMetrics()
    }

    @SuppressLint("MissingPermission")
    fun enrollVoice(durationMs: Long = 4000L, onComplete: (Boolean) -> Unit) {
        if (_isEnrolling.value) return
        val wasMonitoring = captureJob?.isActive == true
        stopMonitoring()

        scope.launch(Dispatchers.Default) {
            _isEnrolling.value = true
            _enrollmentProgress.value = 0f

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SIZE * 4)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            selectNonBluetoothMic(recorder)

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                _isEnrolling.value = false
                onComplete(false)
                return@launch
            }

            val pcm = ShortArray(FRAME_SIZE)
            val filtered = FloatArray(FRAME_SIZE)
            val collectedEnvelopes = mutableListOf<FloatArray>()
            val collectedPitches = mutableListOf<Float>()

            val totalFrames = ((durationMs / 1000f) * (SAMPLE_RATE.toFloat() / FRAME_SIZE)).toInt()
            recorder.startRecording()

            try {
                for (i in 0 until totalFrames) {
                    if (!isActive) break
                    val read = recorder.read(pcm, 0, FRAME_SIZE)
                    if (read == FRAME_SIZE) {
                        for (n in 0 until FRAME_SIZE) {
                            filtered[n] = hpf.process(pcm[n] / 32768f)
                        }
                        val rmsDb = computeRmsDbfs(filtered)
                        val (bandRatio, envelope) = analyzeSpectrum(filtered)
                        val (pitchHz, periodicity) = estimatePitchF0(filtered)

                        // Accept voiced enrollment frames
                        if (rmsDb > -42f && bandRatio > 0.55f && periodicity > 0.38f && pitchHz in 75f..330f) {
                            collectedEnvelopes.add(envelope)
                            collectedPitches.add(pitchHz)
                        }
                    }
                    _enrollmentProgress.value = (i + 1).toFloat() / totalFrames.toFloat()
                }
            } finally {
                runCatching {
                    recorder.stop()
                    recorder.release()
                }
            }

            val success = collectedEnvelopes.size >= 12
            if (success) {
                val avgEnv = FloatArray(BAND_COUNT)
                for (env in collectedEnvelopes) {
                    for (b in 0 until BAND_COUNT) avgEnv[b] += env[b]
                }
                normalizeL2(avgEnv)
                val medianPitch = collectedPitches.sorted()[collectedPitches.size / 2]
                val newProfile = VoiceProfile(medianPitch, avgEnv)
                saveProfile(newProfile)
                _profile.value = newProfile
            }

            _isEnrolling.value = false
            _enrollmentProgress.value = if (success) 1f else 0f
            if (wasMonitoring) startMonitoring()
            onComplete(success)
        }
    }

    private fun processFrame(pcm: ShortArray, filtered: FloatArray) {
        for (i in 0 until FRAME_SIZE) {
            filtered[i] = hpf.process(pcm[i] / 32768f)
        }

        val rmsDb = computeRmsDbfs(filtered)
        val (speechBandRatio, liveEnvelope) = analyzeSpectrum(filtered)
        val (pitchHz, periodicity) = estimatePitchF0(filtered)

        // Adaptive ambient noise floor: tracks slow increases (speeding up), fast decreases (slowing down)
        if (rmsDb < adaptiveNoiseFloorDb + 6f) {
            val alpha = if (rmsDb < adaptiveNoiseFloorDb) 0.08f else 0.015f
            adaptiveNoiseFloorDb = (1f - alpha) * adaptiveNoiseFloorDb + alpha * rmsDb
            adaptiveNoiseFloorDb = adaptiveNoiseFloorDb.coerceIn(-58f, -20f)
        }

        val snrMarginDb = if (consecutiveSpeechFrames > 0) 6.5f else 10.5f
        val passesEnergyGate = rmsDb > (adaptiveNoiseFloorDb + snrMarginDb) && rmsDb > -44f
        val passesWindRejection = speechBandRatio >= 0.58f && periodicity >= 0.35f

        val enrolled = _profile.value
        val similarity = if (enrolled != null) {
            val cosSim = cosineSimilarity(liveEnvelope, enrolled.spectralEnvelope)
            val pitchDiff = kotlin.math.abs(pitchHz - enrolled.fundamentalHz)
            val pitchFactor = if (pitchHz <= 0f) 0.5f else (1f - (pitchDiff / 120f).coerceIn(0f, 0.5f))
            (cosSim * 0.78f + pitchFactor * 0.22f).coerceIn(0f, 1f)
        } else {
            // If user hasn't enrolled yet, rely strictly on wind-rejection + harmonic speech check
            if (passesWindRejection) 0.80f else 0.30f
        }

        val patternThreshold = if (enrolled != null) 0.72f else 0.75f
        val frameIsRiderVoice = passesEnergyGate && passesWindRejection && similarity >= patternThreshold

        if (frameIsRiderVoice) {
            consecutiveSpeechFrames = (consecutiveSpeechFrames + 1).coerceAtMost(10)
        } else {
            consecutiveSpeechFrames = (consecutiveSpeechFrames - 1).coerceAtLeast(0)
        }

        val verified = consecutiveSpeechFrames >= 3
        _metrics.value = DetectorMetrics(
            levelDbfs = rmsDb,
            noiseFloorDbfs = adaptiveNoiseFloorDb,
            speechBandRatio = speechBandRatio,
            estimatedPitchHz = pitchHz,
            patternMatchScore = similarity,
            isVoiceVerified = verified
        )

        if (verified) {
            onVerifiedSpeech()
        }
    }

    private fun selectNonBluetoothMic(recorder: AudioRecord) {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val wiredMic = inputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        val builtInMic = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val preferred = wiredMic ?: builtInMic
        if (preferred != null) {
            recorder.setPreferredDevice(preferred)
        }
    }

    private fun computeRmsDbfs(samples: FloatArray): Float {
        var sumSq = 0.0
        for (s in samples) sumSq += s * s
        val rms = sqrt(sumSq / samples.size).toFloat().coerceAtLeast(1e-6f)
        return (20f * log10(rms)).coerceIn(-65f, 0f)
    }

    private fun analyzeSpectrum(frame: FloatArray): Pair<Float, FloatArray> {
        val real = FloatArray(FRAME_SIZE)
        val imag = FloatArray(FRAME_SIZE)
        for (i in 0 until FRAME_SIZE) {
            val hann = 0.5f * (1f - cos(2.0 * PI * i / (FRAME_SIZE - 1)).toFloat())
            real[i] = frame[i] * hann
        }
        fftRadix2(real, imag)

        // Bin resolution = 16000 / 256 = 62.5 Hz per bin
        var speechEnergy = 1e-6f
        var totalEnergy = 1e-6f
        val envelope = FloatArray(BAND_COUNT)

        // 8 voice sub-bands spanning 300 Hz (bin 5) to 3400 Hz (bin 54)
        val bandEdges = intArrayOf(5, 8, 12, 17, 23, 31, 41, 54, 64)
        for (bin in 3 until FRAME_SIZE / 2) {
            val magSq = real[bin] * real[bin] + imag[bin] * imag[bin]
            totalEnergy += magSq
            if (bin in 5..54) {
                speechEnergy += magSq
            }
        }

        for (b in 0 until BAND_COUNT) {
            var bandSum = 1e-6f
            for (bin in bandEdges[b] until bandEdges[b + 1]) {
                bandSum += real[bin] * real[bin] + imag[bin] * imag[bin]
            }
            envelope[b] = ln(1f + bandSum * 1000f)
        }
        normalizeL2(envelope)

        val ratio = (speechEnergy / totalEnergy).coerceIn(0f, 1f)
        return ratio to envelope
    }

    private fun estimatePitchF0(frame: FloatArray): Pair<Float, Float> {
        val minLag = SAMPLE_RATE / 320 // 50 samples (~320 Hz)
        val maxLag = SAMPLE_RATE / 80  // 200 samples (~80 Hz)
        var energy0 = 1e-6f
        for (s in frame) energy0 += s * s

        var bestLag = -1
        var bestCorr = 0f
        for (lag in minLag until maxLag.coerceAtMost(FRAME_SIZE - 1)) {
            var cross = 0f
            var energyLag = 1e-6f
            val limit = FRAME_SIZE - lag
            for (i in 0 until limit) {
                cross += frame[i] * frame[i + lag]
                energyLag += frame[i + lag] * frame[i + lag]
            }
            val normCorr = cross / sqrt(energy0 * energyLag)
            if (normCorr > bestCorr) {
                bestCorr = normCorr
                bestLag = lag
            }
        }
        val pitchHz = if (bestLag > 0) SAMPLE_RATE.toFloat() / bestLag else 0f
        return pitchHz to bestCorr.coerceIn(0f, 1f)
    }

    private fun fftRadix2(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang).toFloat()
            val wLenI = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wr = 1f
                var wi = 0f
                for (k in 0 until len / 2) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + len / 2] * wr - imag[i + k + len / 2] * wi
                    val vI = real[i + k + len / 2] * wi + imag[i + k + len / 2] * wr
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + len / 2] = uR - vR
                    imag[i + k + len / 2] = uI - vI
                    val nextWr = wr * wLenR - wi * wLenI
                    wi = wr * wLenI + wi * wLenR
                    wr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun normalizeL2(vec: FloatArray) {
        var sumSq = 1e-6f
        for (v in vec) sumSq += v * v
        val inv = 1f / sqrt(sumSq)
        for (i in vec.indices) vec[i] *= inv
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(0f, 1f)
    }

    private fun saveProfile(profile: VoiceProfile) {
        val envStr = profile.spectralEnvelope.joinToString(",")
        prefs.edit()
            .putFloat("f0", profile.fundamentalHz)
            .putString("env", envStr)
            .apply()
    }

    private fun loadSavedProfile(): VoiceProfile? {
        val envStr = prefs.getString("env", null) ?: return null
        val f0 = prefs.getFloat("f0", 0f)
        val arr = envStr.split(",").mapNotNull { it.toFloatOrNull() }.toFloatArray()
        return if (arr.size == BAND_COUNT && f0 > 0f) VoiceProfile(f0, arr) else null
    }

    private class BiquadHighPass(cutoffHz: Double, sampleRate: Double) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        init {
            val w0 = 2.0 * PI * cutoffHz / sampleRate
            val alpha = sin(w0) / sqrt(2.0) // Butterworth Q = 0.7071
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosW0) / 2.0) / a0
            b1 = (-(1.0 + cosW0)) / a0
            b2 = ((1.0 + cosW0) / 2.0) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(x: Float): Float {
            val xd = x.toDouble()
            val y = b0 * xd + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = xd
            y2 = y1; y1 = y
            return y.toFloat()
        }
    }

    companion object {
        private const val TAG = "VoicePatternDetector"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SIZE = 256 // 16ms frames
        private const val BAND_COUNT = 8
    }
}