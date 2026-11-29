package org.praxisog.hermes

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
internal data class HostSpeechLimits(
    val streaming: Boolean? = null,
    @SerialName("max_audio_seconds") val seconds: Int? = null,
    @SerialName("input_sample_rate_hz") val rate: Int? = null,
    @SerialName("max_text_chars") val characters: Int? = null,
)

@Serializable
internal data class HostSpeechModel(val id: String, val label: String, val role: String,
    val capabilities: HostSpeechLimits = HostSpeechLimits(), val ready: Boolean = true)

@Serializable
internal data class HostSpeechCatalog(val models: List<HostSpeechModel>,
    @SerialName("unavailable_sources") val unavailableSources: List<String> = emptyList())

internal val speechJson = Json { ignoreUnknownKeys = true }

internal fun speechUrl(connection: ServerConnection, path: String, model: HostSpeechModel? = null, stream: Boolean = false) =
    connection.profile.url.trimEnd('/').toHttpUrl().newBuilder().addPathSegments("api/bellpull/speech/$path").apply {
        if (model != null) addQueryParameter("model", model.id)
        if (stream) addQueryParameter("stream", "true")
    }.build()

/** Split on whitespace when possible. Count Unicode characters as the host does. */
internal fun hostSpeechPhrases(text: String, limit: Int): Sequence<String> = sequence {
    require(limit > 0) { "The selected voice has an invalid text limit." }
    var start = 0
    while (start < text.length) {
        val end = text.offsetByCodePoints(start, minOf(limit, text.codePointCount(start, text.length)))
        val cut = if (end == text.length) end else {
            val space = (end - 1 downTo start + 1).firstOrNull { text[it].isWhitespace() }
            space ?: end
        }
        text.substring(start, cut).trim().takeIf { it.isNotEmpty() }?.let { yield(it) }
        start = cut
        while (start < text.length && text[start].isWhitespace()) start++
    }
}

/** Bellpull captures 16 kHz mono PCM16 WAV. Prefer a quiet frame near each model limit. */
internal fun hostSpeechRecordings(recording: ByteArray, limits: HostSpeechLimits): Sequence<ByteArray> = sequence {
    val rate = limits.rate ?: 16000
    require(rate in 8000..192000 && (limits.seconds ?: 1) > 0) { "Unsupported speech model audio format." }
    val maxSamples = (limits.seconds?.toLong()?.times(16000) ?: Int.MAX_VALUE.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val frames = (recording.size - 44) / 2
    if (rate == 16000 && frames <= maxSamples) {
        yield(recording)
        return@sequence
    }
    val source = ByteBuffer.wrap(recording).order(ByteOrder.LITTLE_ENDIAN)
    require(frames > 0 && source.getInt(24) == 16000 && source.getShort(22).toInt() == 1 &&
        source.getShort(34).toInt() == 16 && source.getInt(40) == frames * 2) { "Invalid voice recording." }
    fun sample(i: Int) = source.getShort(44 + 2 * i).toInt()
    var from = 0
    while (from < frames) {
        var end = from + minOf(maxSamples, frames - from)
        if (end < frames) {
            val window = minOf(8000, maxSamples / 4)
            val quiet = (end - window until end - 319 step 320).minByOrNull { offset ->
                (offset until offset + 320).sumOf { kotlin.math.abs(sample(it)) }
            }
            if (quiet != null) end = quiet + 160
        }
        val pcm = if (rate == 16000) recording.copyOfRange(44 + 2 * from, 44 + 2 * end) else {
            val count = ((end - from).toLong() * rate / 16000).toInt()
            val output = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(count) { i ->
                val position = i * 16000L
                val a = from + (position / rate).toInt()
                val fraction = position % rate
                output.putShort((sample(a) + (sample(minOf(a + 1, end - 1)) - sample(a)) * fraction / rate).toShort())
            }
            output.array()
        }
        yield(wav(pcm, rate))
        from = end
    }
}
