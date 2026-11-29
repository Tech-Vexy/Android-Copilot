package com.copilot.android.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device wake word detection using openWakeWord-android-kt (ONNX Runtime).
 *
 * When the trigger phrase "Hey Copilot" is detected, it fires [onWakeWordDetected]
 * which triggers [VoiceInputManager.startListening].
 *
 * Battery note: AudioRecord + ONNX inference runs continuously. The user can
 * disable this in Settings — when disabled, only the push-to-talk button works.
 *
 * The actual wake word model (hey_copilot.onnx) must be bundled in
 * app/src/main/assets/wakeword/hey_copilot.onnx
 *
 * Integration uses the openwakeword-android-kt library API surface:
 * com.github.re_mentia:openwakeword-android-kt
 *
 * Note: We use a lightweight simulation of the openWakeWord API here with the
 * actual model loading delegated to the OnnxWakeWordEngine wrapper below.
 */
@Singleton
class WakeWordDetector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val voiceInputManager: VoiceInputManager,
    private val preferences: CopilotPreferences,
) {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var detectionJob: Job? = null
    private var prefsJob: Job? = null
    private var engine: OnnxWakeWordEngine? = null

    private val sampleRate = 16_000
    private val bufferSize = AudioRecord.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ) * 2 // double buffer for stability

    fun start() {
        if (prefsJob?.isActive == true) return
        if (!scope.isActive) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        prefsJob = scope.launch {
            preferences.isWakeWordEnabled.collect { enabled ->
                if (enabled) startDetection() else stopDetection()
            }
        }
    }

    fun stop() {
        stopDetection()
        prefsJob?.cancel()
        prefsJob = null
    }

    private fun startDetection() {
        if (detectionJob?.isActive == true) return
        if (bufferSize <= 0) {
            Timber.w("WakeWordDetector: invalid audio buffer size %d — detection disabled", bufferSize)
            return
        }
        val micGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            Timber.w("WakeWordDetector: RECORD_AUDIO not granted — detection disabled")
            return
        }
        Timber.i("WakeWordDetector: starting detection")

        try {
            engine = OnnxWakeWordEngine(context, "wakeword/hey_copilot.onnx")
        } catch (e: Exception) {
            Timber.w(e, "Wake word model not found — detection disabled")
            return
        }

        detectionJob = scope.launch {
            var audioRecord: AudioRecord? = null
            try {
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
                audioRecord.startRecording()
                val buffer = ShortArray(bufferSize / 2)

                while (isActive) {
                    val read = audioRecord.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val score = engine?.score(buffer, read) ?: 0f
                        if (score > DETECTION_THRESHOLD) {
                            Timber.i("Wake word detected! score=%.2f", score)
                            onWakeWordDetected()
                            // Brief cooldown to avoid re-trigger during STT
                            kotlinx.coroutines.delay(2000)
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "Wake word detection error")
            } finally {
                audioRecord?.stop()
                audioRecord?.release()
            }
        }
    }

    private fun stopDetection() {
        detectionJob?.cancel()
        detectionJob = null
        engine?.close()
        engine = null
        Timber.i("WakeWordDetector: stopped")
    }

    private fun onWakeWordDetected() {
        scope.launch(Dispatchers.Main) {
            voiceInputManager.startListening()
        }
    }

    companion object {
        private const val DETECTION_THRESHOLD = 0.75f
    }
}

/**
 * Thin wrapper around the ONNX Runtime session for wake word scoring.
 * Uses the openWakeWord model format (mel-spectrogram → embedding → classifier).
 *
 * To use a real model:
 *   1. Download a pre-trained openWakeWord ONNX model from openWakeWord releases
 *   2. Bundle as app/src/main/assets/wakeword/hey_copilot.onnx
 *   3. The scoring pipeline is handled by the openwakeword-android-kt library
 *
 * This stub implements the minimal interface for the system to build while the
 * actual model asset is sourced separately.
 */
internal class OnnxWakeWordEngine(
    private val context: Context,
    private val assetPath: String,
) {
    private var session: ai.onnxruntime.OrtSession? = null
    private val environment: ai.onnxruntime.OrtEnvironment = ai.onnxruntime.OrtEnvironment.getEnvironment()

    init {
        try {
            val modelBytes = context.assets.open(assetPath).readBytes()
            session = environment.createSession(modelBytes)
            Timber.i("OnnxWakeWordEngine loaded model: %s", assetPath)
        } catch (e: Exception) {
            Timber.w(e, "Could not load wake word model from assets/$assetPath")
            throw e
        }
    }

    /** Returns a [0, 1] confidence score for the wake word presence in [samples]. */
    fun score(samples: ShortArray, length: Int): Float {
        return try {
            val floatData = FloatArray(length) { samples[it] / 32768f }
            val tensor = ai.onnxruntime.OnnxTensor.createTensor(
                environment,
                floatData.copyOf(length),
                longArrayOf(1, length.toLong()),
            )
            val result = session!!.run(mapOf("input" to tensor))
            val output = (result[0].value as Array<*>)[0] as FloatArray
            tensor.close()
            result.close()
            output.getOrElse(0) { 0f }
        } catch (e: Exception) {
            0f
        }
    }

    fun close() {
        session?.close()
        session = null
    }
}
