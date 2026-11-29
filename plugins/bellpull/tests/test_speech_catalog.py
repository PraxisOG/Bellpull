import io
import json
import os
import unittest
import wave
from unittest.mock import AsyncMock, patch

from aiohttp import FormData, web
from aiohttp.test_utils import TestClient, TestServer

from plugins.bellpull.speech import SpeechProxy
from plugins.bellpull.speech_catalog import Model, steward_workers


def wav(rate=16000, seconds=0.05):
    buf = io.BytesIO()
    with wave.open(buf, "wb") as handle:
        handle.setparams((1, 2, rate, 0, "NONE", ""))
        handle.writeframes(b"\xe1\x04" * int(rate * seconds))
    return buf.getvalue()


class CatalogTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.health = True
        self.api_status = 200
        self.calls = []
        self.api_calls = []

        async def helper(req):
            self.calls.append((req.path, req.headers.get("Authorization")))
            if req.path == "/health":
                return web.json_response(
                    {
                        "tts": "voice-A",
                        "stt": "vendor/recognizer-A",
                        "tts_loaded": True,
                        "stt_loaded": True,
                        "ok": True,
                    },
                    status=200 if self.health else 503,
                )
            return web.json_response({"text": "helper heard it"})

        async def api(req):
            self.api_calls.append((req.path, req.headers.get("Authorization")))
            if req.path == "/v1/models":
                return web.json_response({"data": [{"id": "svc/any-model"}]})
            if self.api_status != 200:
                return web.Response(status=self.api_status, headers={"Retry-After": "2"})
            if req.path.endswith("transcriptions"):
                form = await req.post()
                assert form["model"] == "svc/any-model" and form["file"].file.read() == wav()
                return web.json_response({"text": "registered heard it"})
            body = await req.json()
            assert body["input"] == "hello" and body["model"] == "synth" and body["response_format"] == "wav"
            return web.Response(body=wav(44100), content_type="audio/wav")

        async def start(handler):
            app = web.Application()
            app.router.add_route("*", "/{tail:.*}", handler)
            server = TestServer(app)
            await server.start_server()
            self.addAsyncCleanup(server.close)
            return str(server.make_url("")).rstrip("/")

        helper_url = await start(helper)
        api_url = await start(api)
        self.config = {
            "steward": True,
            "models": [
                {
                    "id": "custom",
                    "model": "svc/any-model",
                    "role": "stt",
                    "base_url": api_url + "/v1",
                    "key_env": "TEST_HOST_SPEECH_KEY",
                    "max_audio_seconds": 1,
                }
            ],
        }
        self.enterContext(
            patch.dict(
                os.environ,
                BELLPULL_SPEECH_URL=helper_url,
                BELLPULL_SPEECH_KEY="helper-secret",
                TEST_HOST_SPEECH_KEY="registered-secret",
            )
        )
        self.enterContext(patch("plugins.bellpull.speech_catalog.settings", return_value=self.config))
        worker = Model(
            "steward/tts/synth",
            "Synth",
            "tts",
            True,
            {"max_text_chars": 10, "streaming": False},
            "synth",
            api_url + "/v1/audio/speech",
        )
        self.discover = self.enterContext(
            patch("plugins.bellpull.speech_catalog.steward_workers", new=AsyncMock(return_value=[worker]))
        )
        self.proxy = SpeechProxy()
        app = web.Application()
        app.on_startup.append(self.proxy.start)

        async def cleanup(_):
            await self.proxy.close()

        app.on_cleanup.append(cleanup)
        for method, path, handler in self.proxy.routes():
            app.router.add_route(method, path, handler)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.base = "/api/bellpull/speech/"

    async def transcribe(self, key, data=None):
        fields = FormData()
        fields.add_field(
            "audio", wav() if data is None else data, filename="audio.wav", content_type="audio/wav"
        )
        return await self.client.post(self.base + "stt", params={"model": key}, data=fields)

    async def test_catalog_routes_mixed_models_without_credentials_crossing(self):
        response = await self.client.get(self.base + "models")
        data = await response.json()
        self.assertEqual(
            {m["id"] for m in data["models"]},
            {"helper/stt/vendor/recognizer-A", "helper/tts/voice-A", "steward/tts/synth", "host/stt/custom"},
        )
        encoded = json.dumps(data)
        for private in ("127.0.0.1", "secret", "base_url", "endpoint", "key_env"):
            self.assertNotIn(private, encoded)
        self.assertEqual(
            (await (await self.transcribe("helper/stt/vendor/recognizer-A")).json())["text"],
            "helper heard it",
        )
        self.assertEqual(
            (await (await self.transcribe("host/stt/custom")).json())["text"], "registered heard it"
        )
        res = await self.client.post(
            self.base + "tts",
            params={"model": "steward/tts/synth"},
            json={"text": "hello", "stream": True},
            headers={"Authorization": "Bearer phone-secret"},
        )
        self.assertEqual(res.status, 200)
        self.assertEqual(res.headers["X-Audio-Sample-Rate"], "48000")
        self.assertEqual(await res.read(), b"\xe1\x04" * 2400)
        native = await self.client.post(
            self.base + "tts", params={"model": "steward/tts/synth"}, json={"text": "hello"}
        )
        self.assertEqual(native.content_type, "audio/wav")
        self.assertEqual(await native.read(), wav(44100))
        self.assertTrue(all(key == "Bearer helper-secret" for _, key in self.calls))
        self.assertIn(("/v1/audio/transcriptions", "Bearer registered-secret"), self.api_calls)
        self.assertIn(("/v1/audio/speech", None), self.api_calls)
        self.discover.assert_awaited_once()

    async def test_unavailable_models_do_not_redirect_to_default(self):
        await self.client.get(self.base + "models")
        self.health = False
        self.proxy.catalog.expires = 0
        data = await (await self.client.get(self.base + "models")).json()
        self.assertEqual(data["unavailable_sources"], ["helper"])
        self.assertFalse(
            next(m for m in data["models"] if m["role"] == "stt" and m["id"].startswith("helper/"))["ready"]
        )
        self.assertEqual((await self.transcribe("helper/stt/vendor/recognizer-A")).status, 503)
        self.assertEqual((await self.transcribe("steward/tts/synth")).status, 400)
        self.assertEqual((await self.transcribe("https://elsewhere.invalid")).status, 404)
        self.assertEqual((await self.transcribe("host/stt/custom", wav(seconds=2))).status, 400)
        self.assertEqual(
            (await self.client.get(self.base + "stt/stream", params={"model": "host/stt/custom"})).status, 501
        )
        self.assertEqual(
            (
                await self.client.post(
                    self.base + "tts", params={"model": "steward/tts/synth"}, json={"text": "x" * 11}
                )
            ).status,
            400,
        )
        self.api_status = 429
        response = await self.transcribe("host/stt/custom")
        self.assertEqual((response.status, response.headers.get("Retry-After")), (429, "2"))
        self.assertNotIn("/stt", [p for p, _ in self.calls])

    async def test_steward_id_survives_move_and_prefers_ready_placement(self):
        rows = [
            {
                "model": "another",
                "role": "stt",
                "label": "Another model",
                "ready": ready,
                "endpoint": f"http://127.0.0.1:{port}/v1/audio/transcriptions",
            }
            for ready, port in [(False, 1234), (True, 5678)]
        ]
        process = AsyncMock()
        process.returncode = 0
        process.communicate.return_value = (
            json.dumps({"ok": True, "result": {"workers": rows}}).encode(),
            b"",
        )
        with patch("asyncio.create_subprocess_exec", return_value=process):
            result = await steward_workers()
        self.assertEqual(
            [(m.id, m.ready, m.endpoint) for m in result],
            [("steward/stt/another", True, rows[1]["endpoint"])],
        )

    async def test_registered_provider_works_without_steward(self):
        self.config["steward"] = False
        self.assertEqual((await self.transcribe("host/stt/custom")).status, 200)
        self.discover.assert_not_awaited()
