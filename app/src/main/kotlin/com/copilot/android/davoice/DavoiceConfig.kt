package com.copilot.android.davoice

import com.copilot.android.BuildConfig
import com.copilot.android.davoice.util.Json
import com.copilot.android.davoice.util.Obj

/** What you would tune for your own app: license, wake word, speaker verification and the audio routing. */
object DavoiceConfig {
    /** DaVoice license key; set DAVOICE_LICENSE_KEY in local.properties or the environment at build time. */
    val DAVOICE_LICENSE_KEY: String get() = BuildConfig.DAVOICE_LICENSE_KEY

    data class WakeWordModel(val assetName: String, val threshold: Float, val bufferCount: Int, val msBetweenCallbacks: Long)

    /** Bundled wake-word model(s) in app/src/main/assets (the engine also needs its shared front end, layer1.dm). */
    val WAKE_WORDS = listOf(WakeWordModel("hey_davoice_model_28_06042026.dm", threshold = 0.999f, bufferCount = 3, msBetweenCallbacks = 1000L))
    const val WAKE_PHRASE = "Hey DaVoice"

    // Speaker verification
    const val SV_MODEL_ASSET = "sv.dm"
    const val SV_ONBOARDING_SAMPLE_COUNT = 5
    const val SV_DECISION_THRESHOLD = 0.34f
    const val SV_MATCH_HOLD_MS = 750L
    const val SV_VERIFY_HOP_SECONDS = 0.25f
    const val SV_ENROLLMENT_FILE = "sv_enrollment.json"
    /** The owner's id in the speaker set. */
    const val SV_SPEAKER_ID = "owner"

    /** The shared audio-routing JSON for wake word, STT and TTS (same values as the DaVoice example apps). */
    val audioRouting: Obj = mapOf(
        "WakewordAEC" to mapOf("regular" to false, "duringTTS" to false),
        "default" to route(listOf("mixWithOthers", "bluetoothHighQualityRecording", "allowAirPlay", "defaultToSpeaker"), "bluetoothHighQualityMic", "none"),
        "byOutputPort" to mapOf(
            "carAudio" to route(listOf("mixWithOthers", "allowBluetooth", "allowBluetoothA2DP", "allowAirPlay", "overrideMutedMicrophoneInterruption"), "none"),
            "builtInReceiver" to route(listOf("mixWithOthers", "allowBluetoothA2DP", "allowAirPlay", "defaultToSpeaker"), "builtInMic"),
            "builtInSpeaker" to route(listOf("mixWithOthers", "allowBluetoothA2DP", "allowAirPlay", "defaultToSpeaker"), "builtInMic"),
            "bluetoothA2DP" to route(listOf("mixWithOthers", "bluetoothHighQualityRecording", "allowAirPlay"), "bluetoothHighQualityMic", "none"),
            "bluetoothHFP" to route(listOf("mixWithOthers", "bluetoothHighQualityRecording", "allowAirPlay"), "bluetoothHighQualityMic", "none"),
            "headphones" to route(listOf("mixWithOthers", "allowBluetoothA2DP", "allowAirPlay"), "builtInMic"),
        ),
        "WhenPlayingAudio" to mapOf("onPlay" to mapOf("options" to listOf("duckOthers")), "onFinishPlaying" to mapOf("notifyOthers" to true)),
        "STTDuckingConfig" to mapOf("onUnpause" to mapOf("options" to listOf("duckOthers")), "onPause" to mapOf("notifyOthers" to true)),
        "wakeWordDuringTTS" to mapOf("threshold" to 0.9, "buffer_cnt" to 1),
    )

    private fun route(options: List<String>, preferredInput: String, forceFallback: String? = null): Obj =
        linkedMapOf<String, Any?>("category" to "playAndRecord", "mode" to "default", "options" to options, "preferredInput" to preferredInput)
            .also { if (forceFallback != null) it["forceFallback"] = forceFallback }

    fun audioRoutingJson(routing: Obj = audioRouting) = Json.stringify(routing)

    /** Silence after the last word before the request is sent. */
    const val SILENCE_TIMEOUT_MS = 2000L
}
