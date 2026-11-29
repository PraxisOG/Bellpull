package org.praxisog.hermes

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

internal enum class VoiceRecognition { LOCAL, PRIVATE_SERVER }
internal data class VoiceConfiguration(val endpoint: String = "", val key: String = "", val model: String = "whisper-1",
    val rate: Float = 1.05f, val pauseMs: Int = 1600, val concise: Boolean = true,
    val recognition: VoiceRecognition = if (endpoint.isBlank()) VoiceRecognition.LOCAL else VoiceRecognition.PRIVATE_SERVER,
    val output: VoiceOutputConfiguration = VoiceOutputConfiguration(),
    val announcements: VoiceAnnouncements = VoiceAnnouncements(),
    val transcribeViaServer: Boolean = false,
    val allowLocalTranscriptionFallback: Boolean = false,
    val voiceInstruction: String = VOICE_PRESET,
    val typedInstructionEnabled: Boolean = false,
    val typedInstruction: String = "",
    val allowSystemOutputFallback: Boolean = false,
    val hostInput: HostSpeechModel? = null) {
    override fun toString() = "VoiceConfiguration(credentials=redacted)"
}

internal enum class ConversationVoiceRoute(val label: String) {
    PROFILE("Profile defaults"), LOCAL("On this device"), SERVER("Server"), SERVER_FALLBACK("Server with on-device fallback");

    fun applyTo(defaults: VoiceConfiguration): VoiceConfiguration = when (this) {
        PROFILE -> defaults
        LOCAL -> defaults.copy(recognition = VoiceRecognition.LOCAL, transcribeViaServer = false,
            output = defaults.output.copy(engine = VoiceOutputEngine.SYSTEM), allowLocalTranscriptionFallback = false)
        SERVER, SERVER_FALLBACK -> defaults.copy(transcribeViaServer = true,
            output = defaults.output.copy(engine = VoiceOutputEngine.SERVER_MOSS),
            allowLocalTranscriptionFallback = this == SERVER_FALLBACK, allowSystemOutputFallback = this == SERVER_FALLBACK)
    }
}

/** Recheck at each permission/service boundary; a model can be deleted while a dialog is open. */
internal fun VoiceConfiguration.startProblem(localProblem: () -> String?): String? =
    if (transcribeViaServer) null else when (recognition) {
        VoiceRecognition.LOCAL -> localProblem()
        VoiceRecognition.PRIVATE_SERVER -> if (endpoint.isBlank())
            "Configure your selected private transcription service first." else null
    }

@Suppress("DEPRECATION")
internal class VoiceSettings(private val prefs: SharedPreferences) {
    constructor(context: Context, profileId: String) : this(EncryptedSharedPreferences.create(context, "bellpull_voice_$profileId",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM))
    fun route(session: String?): ConversationVoiceRoute {
        val saved = session?.let { prefs.getString("chat_voice_$it", null) }
        return ConversationVoiceRoute.entries.firstOrNull { it.name == saved } ?: ConversationVoiceRoute.PROFILE
    }
    fun forConversation(session: String?) = route(session).applyTo(read())
    fun saveRoute(session: String, route: ConversationVoiceRoute) {
        val edit = prefs.edit()
        if (route == ConversationVoiceRoute.PROFILE) edit.remove("chat_voice_$session") else edit.putString("chat_voice_$session", route.name)
        check(edit.commit()) { "Could not save this conversation’s voice choice." }
    }
    private fun hostModel(key: String) = prefs.getString(key, null)?.let { speechJson.decodeFromString<HostSpeechModel>(it) }
    fun read() = VoiceConfiguration(prefs.getString("endpoint", "").orEmpty(), prefs.getString("key", "").orEmpty(),
        prefs.getString("model", "whisper-1").orEmpty(), prefs.getFloat("rate", 1.05f), prefs.getInt("pause", 1600), prefs.getBoolean("concise", true),
        prefs.getString("recognition", null)?.let(VoiceRecognition::valueOf)
            ?: if (prefs.getString("endpoint", "").isNullOrBlank()) VoiceRecognition.LOCAL else VoiceRecognition.PRIVATE_SERVER,
        VoiceOutputConfiguration(
            engine = VoiceOutputEngine.decode(prefs.getString("output", null)),
            kokoroVoice = prefs.getString("kokoro_voice", "af_heart").orEmpty(),
            speaker = prefs.getString("speaker", "ryan").orEmpty(), language = prefs.getString("language", "english").orEmpty(),
            temperature = prefs.getFloat("temperature", .9f), topP = prefs.getFloat("top_p", 1f), topK = prefs.getInt("top_k", 50),
            repetition = prefs.getFloat("repetition", 1.05f), seed = prefs.getLong("seed", -1), volume = prefs.getFloat("volume", 1f),
            pocketSteps = prefs.getInt("pocket_steps", 5), pocketTemperature = prefs.getFloat("pocket_temperature", .7f),
            pocketChunkFrames = prefs.getInt("pocket_chunk_frames", 15), hostModel = hostModel("host_tts")),
        VoiceAnnouncements(prefs.getBoolean("announce_tools", true), prefs.getBoolean("announce_web_search", true),
            prefs.getBoolean("announce_thinking", true), prefs.getBoolean("announce_working", true)),
        prefs.getBoolean("stt_server", false), prefs.getBoolean("stt_local_fallback", false),
        voiceInstruction = prefs.getString("voice_instruction", VOICE_PRESET) ?: VOICE_PRESET,
        typedInstructionEnabled = prefs.getBoolean("typed_instruction_enabled", false),
        typedInstruction = prefs.getString("typed_instruction", "").orEmpty(), hostInput = hostModel("host_stt"))
    fun save(value: VoiceConfiguration) {
        require(value.voiceInstruction.length <= MAX_INSTRUCTION_LENGTH && value.typedInstruction.length <= MAX_INSTRUCTION_LENGTH)
        value.output.validated()
        if (!value.transcribeViaServer && value.recognition == VoiceRecognition.PRIVATE_SERVER) {
            org.praxisog.hermes.core.PrivateTranscription.validateEndpoint(value.endpoint)
            require(value.model.isNotBlank() && value.model.length <= 200)
        }
        check(prefs.edit().putString("endpoint", value.endpoint.trim()).putString("key", value.key.trim()).putString("model", value.model.trim())
            .putString("kokoro_voice", value.output.kokoroVoice)
            .putString("output", value.output.engine.id).putString("speaker", value.output.speaker).putString("language", value.output.language)
            .putFloat("temperature", value.output.temperature).putFloat("top_p", value.output.topP).putInt("top_k", value.output.topK)
            .putFloat("repetition", value.output.repetition).putLong("seed", value.output.seed).putFloat("volume", value.output.volume)
            .putInt("pocket_steps", value.output.pocketSteps).putFloat("pocket_temperature", value.output.pocketTemperature)
            .putInt("pocket_chunk_frames", value.output.pocketChunkFrames)
            .putString("voice_instruction", value.voiceInstruction)
            .putBoolean("typed_instruction_enabled", value.typedInstructionEnabled)
            .putString("typed_instruction", value.typedInstruction)
            .putString("host_stt", value.hostInput?.let { speechJson.encodeToString(it) })
            .putString("host_tts", value.output.hostModel?.let { speechJson.encodeToString(it) })
            .putBoolean("stt_server", value.transcribeViaServer)
            .putBoolean("stt_local_fallback", value.allowLocalTranscriptionFallback)
            .putString("recognition", value.recognition.name).putFloat("rate", value.rate.coerceIn(.7f, 1.5f))
            .putInt("pause", value.pauseMs.coerceIn(1000, 3500)).putBoolean("concise", value.concise)
            .putBoolean("announce_tools", value.announcements.tools).putBoolean("announce_web_search", value.announcements.webSearch)
            .putBoolean("announce_thinking", value.announcements.thinking).putBoolean("announce_working", value.announcements.working).commit())
    }
    // Older builds stored a single recovery slot for the entire profile.
    private fun pendingValue(sessionId: String, key: String): String? =
        prefs.getString("$key:$sessionId", null) ?: if (prefs.getString("pending_session", null) == sessionId)
            prefs.getString(key, null) else null

    fun pending(sessionId: String): String = pendingValue(sessionId, "pending_text").orEmpty()
    fun pendingRequest(sessionId: String): String? = pendingValue(sessionId, "pending_request")

    fun saveRequest(sessionId: String, requestId: String?) {
        val edit = prefs.edit().putString("pending_request:$sessionId", requestId)
        if (prefs.getString("pending_session", null) == sessionId) edit.remove("pending_request")
        check(edit.commit())
    }

    fun saveTranscript(sessionId: String, text: String) {
        val edit = prefs.edit().remove("pending_request:$sessionId")
        if (text.isEmpty()) edit.remove("pending_text:$sessionId")
        else edit.putString("pending_text:$sessionId", text.take(12000))
        if (prefs.getString("pending_session", null) == sessionId) {
            edit.remove("pending_session").remove("pending_text").remove("pending_request")
        }
        check(edit.commit())
    }
    fun playback(sessionId: String): String? = prefs.getString("playback_session", null)?.takeIf { it == sessionId }
        ?.let { prefs.getString("playback_text", null) }
    fun savePlayback(sessionId: String, text: String, interrupted: Boolean) {
        check(prefs.edit().putString("playback_session", sessionId).putString("playback_text", text.takeLast(1200))
            .putBoolean("playback_interrupted", interrupted).commit())
    }
    fun interrupted(sessionId: String) = prefs.getString("playback_session", null) == sessionId && prefs.getBoolean("playback_interrupted", false)
    fun clear(): Boolean = prefs.edit().clear().commit()
}
