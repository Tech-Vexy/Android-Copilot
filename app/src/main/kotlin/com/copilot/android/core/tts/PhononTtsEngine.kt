package com.copilot.android.core.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.content.Context
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.audio.texttospeech.TtsStream
import com.google.mediapipe.tasks.audio.texttospeech.WordTimestamp
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device text-to-speech powered by the MediaPipe Phonon 31M model
 * (`phonon_int8.litertlm`, ~87 MB, English-only, CPU delegate).
 *
 * The model bundle is not shipped inside the app; [ensureReady] downloads it
 * once from Hugging Face into `filesDir`. Synthesis streams clause-by-clause
 * via [TextToSpeech.synthesizeStream] and the PCM chunks are written straight
 * to an [AudioTrack], so playback starts after the first clause and [stop]
 * interrupts within a few milliseconds.
 */
@Singleton
class PhononTtsEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val modelFile = File(context.filesDir, MODEL_FILE_NAME)

    private val initMutex = Mutex()
    private var tts: TextToSpeech? = null
    private var initialised: CompletableDeferred<Boolean>? = null

    private var audioTrack: AudioTrack? = null
    private var playbackJob: Job? = null
    private var generation = 0L

    // Token-to-speech streaming state
    private var ttsStream: TtsStream? = null
    private var streamReaderJob: Job? = null
    private val streamMutex = Mutex()

    /**
     * Active voice for per-utterance [SynthesisOptions]. Set from the user's
     * persona preference; [availableVoices] lists what the model supports.
     */
    @Volatile
    var voiceId: String = DEFAULT_VOICE_ID

    /**
     * Word-level timestamps emitted by Phonon as audio chunks are produced.
     * Consumers can drive talking-avatar animation or karaoke-style captions.
     */
    private val _spokenWords = MutableSharedFlow<WordTimestamp>(extraBufferCapacity = 128)
    val spokenWords: SharedFlow<WordTimestamp> = _spokenWords.asSharedFlow()

    /** Voices bundled in the loaded model (empty until [ensureReady] succeeds). */
    fun availableVoices(): List<com.google.mediapipe.tasks.audio.texttospeech.VoiceInfo> =
        tts?.listVoices() ?: emptyList()

    /** Whether the model bundle is already on disk (no network needed). */
    fun isModelDownloaded(): Boolean = modelFile.isFile && modelFile.length() > MIN_MODEL_BYTES

    /**
     * Ensures the model file exists and the task is initialised.
     * Returns false when the model cannot be obtained or the task fails to
     * start — callers should fall back to the platform TTS engine.
     */
    suspend fun ensureReady(): Boolean {
        if (!isModelDownloaded() && !downloadModel()) return false
        return initialise()
    }

    private suspend fun initialise(): Boolean = initMutex.withLock {
        initialised?.let { return it.await() }
        val deferred = CompletableDeferred<Boolean>()
        initialised = deferred
        try {
            val options = TextToSpeechOptions(
                baseOptions = BaseOptions.builder()
                    .setModelAssetPath(modelFile.absolutePath)
                    .setDelegate(Delegate.CPU)
                    .build(),
                defaultVoiceId = DEFAULT_VOICE_ID,
                cacheDir = context.cacheDir.absolutePath,
            )
            val engine = withContext(Dispatchers.IO) { TextToSpeech.create(options) }
            tts = engine
            Timber.i("Phonon TTS initialised")
            deferred.complete(true)
        } catch (e: Exception) {
            Timber.w(e, "Phonon TTS initialisation failed")
            deferred.complete(false)
        }
        deferred.await()
    }

    /**
     * Synthesizes [text] and plays it. [onFinished] runs on completion,
     * cancellation, or error — exactly once per call.
     */
    fun speak(text: String, onFinished: () -> Unit) {
        val engine = tts ?: run {
            Timber.w("Phonon TTS speak() called before ensureReady()")
            onFinished()
            return
        }
        stop()
        val gen = generation
        playbackJob = scope.launch {
            var finished = false
            fun finish() {
                if (!finished) {
                    finished = true
                    onFinished()
                }
            }
            try {
                engine.synthesizeStream(text, SynthesisOptions(voiceId = voiceId)).collect { chunk ->
                    if (gen != generation) return@collect
                    writePcm(chunk.samples, chunk.sampleRateHz)
                    chunk.wordTimestamps.forEach { _spokenWords.tryEmit(it) }
                }
                drainAndStop()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.w(e, "Phonon TTS synthesis failed")
            } finally {
                if (gen == generation) releaseAudioTrack()
                finish()
            }
        }
    }

    /**
     * Opens a [TtsStream] for token-to-speech: call [appendStreamText] with
     * LLM deltas as they arrive, then [finishStream] when the response
     * completes. Returns false when Phonon isn't ready — callers should fall
     * back to [speak] with the full text.
     */
    fun beginStream(onFinished: (() -> Unit)? = null): Boolean {
        val engine = tts ?: return false
        stop()
        val gen = generation
        val stream = try {
            engine.openStream(SynthesisOptions(voiceId = voiceId))
        } catch (e: Exception) {
            Timber.w(e, "Phonon openStream failed")
            return false
        }
        ttsStream = stream
        var finishedNotified = false
        fun notifyFinished() {
            if (!finishedNotified) {
                finishedNotified = true
                onFinished?.invoke()
            }
        }
        streamReaderJob = scope.launch {
            try {
                while (isActive) {
                    val chunk = withContext(Dispatchers.IO) { stream.readNext() } ?: break
                    if (gen != generation) break
                    writePcm(chunk.samples, chunk.sampleRateHz)
                    chunk.wordTimestamps.forEach { _spokenWords.tryEmit(it) }
                }
                drainAndStop()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Phonon stream read failed")
            } finally {
                if (gen == generation) {
                    releaseAudioTrack()
                    notifyFinished()
                }
            }
        }
        return true
    }

    fun appendStreamText(delta: String) {
        val stream = ttsStream ?: return
        if (delta.isEmpty()) return
        scope.launch {
            streamMutex.withLock {
                runCatching { stream.pushText(delta) }
                    .onFailure { Timber.w(it, "Phonon pushText failed") }
            }
        }
    }

    fun finishStream() {
        val stream = ttsStream ?: return
        ttsStream = null
        scope.launch {
            streamMutex.withLock {
                runCatching { stream.finishInput() }
            }
            runCatching { stream.close() }
        }
    }

    fun stop() {
        generation++
        playbackJob?.cancel()
        playbackJob = null
        streamReaderJob?.cancel()
        streamReaderJob = null
        ttsStream?.let { stream ->
            ttsStream = null
            scope.launch {
                runCatching { stream.cancel() }
                runCatching { stream.close() }
            }
        }
        runCatching { tts?.cancel() }
        runCatching {
            audioTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
                it.flush()
                it.stop()
            }
        }
    }

    fun close() {
        stop()
        playbackJob?.cancel()
        scope.cancel()
        runCatching { tts?.close() }
        tts = null
        releaseAudioTrack()
    }

    // ------------------------------------------------------------------
    // Playback
    // ------------------------------------------------------------------

    private fun writePcm(samples: FloatArray, sampleRateHz: Int) {
        val track = audioTrack ?: createAudioTrack(sampleRateHz) ?: return
        if (track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) < 0) {
            Timber.w("AudioTrack write failed")
        }
    }

    private fun drainAndStop() {
        val track = audioTrack ?: return
        runCatching {
            track.stop()
            track.release()
        }
        audioTrack = null
    }

    private fun releaseAudioTrack() {
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    private fun createAudioTrack(sampleRateHz: Int): AudioTrack? {
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            ).coerceAtLeast(4096)
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { it.play() }
                .also { audioTrack = it }
        } catch (e: Exception) {
            Timber.w(e, "Could not create AudioTrack for Phonon TTS")
            null
        }
    }

    // ------------------------------------------------------------------
    // Model download
    // ------------------------------------------------------------------

    private suspend fun downloadModel(): Boolean = withContext(Dispatchers.IO) {
        val partFile = File(modelFile.parentFile, "$MODEL_FILE_NAME.part")
        try {
            val connection = URL(MODEL_URL).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = true
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Timber.w("Phonon model download failed: HTTP %d", connection.responseCode)
                return@withContext false
            }
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                partFile.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var read: Int
                    var downloaded = 0L
                    var lastLoggedPct = -1
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val pct = (downloaded * 100 / total).toInt()
                            if (pct != lastLoggedPct && pct % 10 == 0) {
                                Timber.i("Phonon model download: %d%%", pct)
                                lastLoggedPct = pct
                            }
                        }
                    }
                }
            }
            connection.disconnect()
            if (!partFile.renameTo(modelFile)) {
                Timber.w("Could not move Phonon model into place")
                return@withContext false
            }
            Timber.i("Phonon model downloaded (%d bytes)", modelFile.length())
            true
        } catch (e: Exception) {
            Timber.w(e, "Phonon model download failed")
            false
        } finally {
            partFile.delete()
        }
    }

    private companion object {
        const val MODEL_FILE_NAME = "phonon_int8.litertlm"
        const val MODEL_URL =
            "https://huggingface.co/litert-community/phonon-31m-en/resolve/main/phonon_int8.litertlm"
        const val DEFAULT_VOICE_ID = "freya"
        const val MIN_MODEL_BYTES = 10L * 1024 * 1024
    }
}
