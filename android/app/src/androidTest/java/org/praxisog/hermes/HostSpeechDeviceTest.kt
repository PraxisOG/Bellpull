package org.praxisog.hermes

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.praxisog.hermes.core.HermesClient
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Opt-in live test with a disposable profile, scoped host relay, and prerecorded microphone input. */
class HostSpeechDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun selectSaveReopenAndSpeakOneHermesTurn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("hostSpeechFixture") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "org.praxisog.hermes.fixture")
        val id = "host-speech-fixture"
        val connection = ServerConnection(ServerProfile(id, "Speech fixture", "http://127.0.0.1:18683"), "bellpull-speech-fixture")
        val catalog = ProfileSpeechTransport(connection).use { checkNotNull(it.catalog()) }
        fun choice(role: String) = catalog.models.single { it.role == role && it.id == args.getString(role) && it.ready }
        val input = choice("stt")
        val output = choice("tts")
        val settings = VoiceSettings(context, id)
        settings.save(VoiceConfiguration(transcribeViaServer = true, output = VoiceOutputConfiguration(engine = VoiceOutputEngine.SERVER_MOSS)))
        val lab = VoiceOutputLab(context, serverConnection = { connection })
        var page by mutableStateOf("input")
        ui.setContent {
            val saved = remember(page) { settings.read() }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (page == "input") VoiceSettingsEditor(saved, true, { settings.save(it); page = "output" }, connection = connection)
                else VoiceOutputSettings(saved, lab, true, connection = connection) { settings.save(it); page = "done" }
            }
        }
        fun select(label: String, save: String) {
            ui.onNodeWithText("Server default").performScrollTo().performClick()
            ui.waitUntil(15000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(label).performClick()
            ui.onNodeWithText(save).performScrollTo().performClick()
        }
        select(input.label, "Save voice settings")
        select(output.label, "Save voice output")
        ui.runOnIdle { assertEquals("done", page); page = "input" }
        ui.onNodeWithText(input.label).assertExists()
        val config = VoiceSettings(context, id).read()
        assertEquals(input.id, config.hostInput?.id)
        assertEquals(output.id, config.output.hostModel?.id)
        val recording = File(context.filesDir, "host-speech-fixture.wav").readBytes()
        val text = ProfileSpeechTransport(connection, inputModel = config.hostInput).use { it.stt(recording) }
        assertTrue(text, text.contains("bicycle", ignoreCase = true))
        val hermes = HermesClient(connection.profile.url, { connection.key }, memoryScopeKey = "bellpull-speech-fixture")
        val reply = try {
            val title = "Bellpull Android speech check " + UUID.randomUUID().toString().take(8)
            val session = checkNotNull(hermes.createSession(title).valueOrNull())
            val admission = checkNotNull(hermes.submitRun(session.id,
                "Repeat this sentence as a brief voice reply: $text", UUID.randomUUID().toString()).valueOrNull())
            val until = SystemClock.elapsedRealtime() + 120000
            var run = hermes.runStatus(admission.runId).valueOrNull()
            while (run?.isTerminal != true && SystemClock.elapsedRealtime() < until) {
                SystemClock.sleep(500)
                run = hermes.runStatus(admission.runId).valueOrNull()
            }
            check(run?.status == "completed") { "Speech fixture run ended in ${run?.status}" }
            checkNotNull(run.output).also { check(it.isNotBlank()) }
        } finally { hermes.close() }
        val completion = CountDownLatch(1)
        val started = CountDownLatch(1)
        val failure = AtomicReference<String>()
        val voice = lab.output(config)
        try {
            ui.runOnIdle {
                voice.prepare({ voice.speak(reply, { started.countDown() }, { completion.countDown() }) },
                    { failure.set(it); completion.countDown() })
            }
            assertTrue("Playback deadline", completion.await(60, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(0L, started.count)
            android.util.Log.i("BellpullHostSpeechTest", "input=${input.id} output=${output.id} transcript=$text reply=$reply playback=completed")
        } finally {
            ui.runOnIdle { voice.close() }
            settings.clear()
        }
    }
}
