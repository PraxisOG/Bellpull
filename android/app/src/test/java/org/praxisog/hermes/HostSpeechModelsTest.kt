package org.praxisog.hermes

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostSpeechModelsTest {
    private val input = HostSpeechModel("source/stt/A & B", "Artist input", "stt", HostSpeechLimits(streaming = false, seconds = 1))
    private val output = HostSpeechModel("custom/tts/声?", "Host voice", "tts", HostSpeechLimits(characters = 5))

    @Test fun modelsStayScopedAcrossProfilesAndConversationOverrides() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        fun settings(id: String) = VoiceSettings(ctx.getSharedPreferences(id, Context.MODE_PRIVATE))
        val first = settings("model-first")
        val other = settings("model-second")
        first.clear(); other.clear()
        val old = first.read().copy(transcribeViaServer = true, output = VoiceOutputConfiguration(engine = VoiceOutputEngine.SERVER_MOSS))
        first.save(old)
        assertNull(settings("model-first").read().hostInput)
        first.save(old.copy(hostInput = input, output = old.output.copy(hostModel = output)))
        val saved = settings("model-first").read()
        assertEquals(input, saved.hostInput)
        assertEquals(output, saved.output.hostModel)
        assertEquals(input, ConversationVoiceRoute.SERVER.applyTo(saved).hostInput)
        assertFalse(ConversationVoiceRoute.LOCAL.applyTo(saved).transcribeViaServer)
        assertNull(other.read().output.hostModel)
        first.save(saved.copy(hostInput = null))
        assertEquals(output, first.read().output.hostModel)
    }

    @Test fun queryUsesOpaqueIdOnProfileAndDefaultStillOmitsIt() {
        val c = ServerConnection(ServerProfile("one", "Profile", "https://example.test/p/one/"), "fixture")
        val url = speechUrl(c, "stt/stream", input)
        assertEquals("/p/one/api/bellpull/speech/stt/stream", url.encodedPath)
        assertEquals(input.id, url.queryParameter("model"))
        assertEquals(output.id, speechUrl(c, "tts", output, true).queryParameter("model"))
        assertNull(speechUrl(c, "stt").query)
    }

    @Test fun modelLimitsPreserveSamplesAndUnicodeWords() {
        val pcm = ByteArray(16000 * 2 * 3) { ((it / 2) % 101).toByte() }
        val chunks = hostSpeechRecordings(wav(pcm), input.capabilities).toList()
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.size in 46..32044 })
        assertArrayEquals(pcm, chunks.map { it.copyOfRange(44, it.size) }.reduce { a, b -> a + b })
        val resampled = hostSpeechRecordings(wav(pcm), HostSpeechLimits(rate = 8000)).single()
        assertEquals(8000, ByteBuffer.wrap(resampled).order(ByteOrder.LITTLE_ENDIAN).getInt(24))
        assertEquals(44 + pcm.size / 2, resampled.size)
        val phrases = hostSpeechPhrases("🚲🚲🚲🚲🚲🚲 next sentence", 5).toList()
        assertTrue(phrases.all { it.codePointCount(0,it.length) <= 5 })
        assertEquals("🚲🚲🚲🚲🚲🚲nextsentence", phrases.joinToString("").replace(" ", ""))
    }
}
