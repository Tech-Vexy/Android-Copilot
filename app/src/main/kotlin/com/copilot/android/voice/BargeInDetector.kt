package com.copilot.android.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Full-duplex barge-in detector: while the agent is speaking, watches the
 * microphone with a lightweight [AudioRecord] energy VAD. When the user starts
 * talking loudly enough to be deliberate speech (not speaker bleed), [onBargeIn]
 * fires so playback can be aborted and the mic handed to the listener.
 *
 * Thresholds are deliberately conservative: TTS plays through the speaker and
 * leaks into the mic, so only sustained, clearly-above-playback energy triggers.
 */
@Singleton
class BargeInDetector @Inject constructor() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    @Volatile
    private var armed = false

    /**
     * Starts monitoring. [onBargeIn] is invoked once per [start] call when
     * speech is detected; the detector disarms itself afterwards.
     */
    fun start(onBargeIn: () -> Unit) {
        stop()
        armed = true
        monitorJob = scope.launch {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(1280)
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
            } catch (e: Exception) {
                Timber.w(e, "Barge-in AudioRecord failed")
                return@launch
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return@launch
            }
            val buf = ShortArray(minBuf / 2)
            var loudFrames = 0
            record.startRecording()
            try {
                while (isActive && armed) {
                    val read = record.read(buf, 0, buf.size)
                    if (read <= 0) continue
                    if (rms(buf, read) >= SPEECH_RMS_THRESHOLD) {
                        loudFrames++
                        if (loudFrames >= REQUIRED_LOUD_FRAMES) {
                            Timber.i("Barge-in speech detected")
                            armed = false
                            onBargeIn()
                            break
                        }
                    } else {
                        loudFrames = 0
                    }
                }
            } finally {
                runCatching { record.stop() }
                record.release()
            }
        }
    }

    fun stop() {
        armed = false
        monitorJob?.cancel()
        monitorJob = null
    }

    private fun rms(buf: ShortArray, count: Int): Double {
        var sum = 0.0
        for (i in 0 until count) {
            val v = buf[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / count)
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        /** RMS of 16-bit PCM; ~speaker bleed stays well below this. */
        const val SPEECH_RMS_THRESHOLD = 2200.0
        /** ~20 ms frames → ~260 ms of sustained loud speech to trigger. */
        const val REQUIRED_LOUD_FRAMES = 13
    }
}
