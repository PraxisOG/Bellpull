"""Private speech routes and the public, host-scoped list of model choices."""

import asyncio
from dataclasses import dataclass, field, replace
import json
import os
from pathlib import Path
import re
import shutil
import time
from urllib.parse import quote, urlsplit

import aiohttp


@dataclass
class Model:
    id: str
    label: str
    role: str
    ready: bool
    capabilities: dict
    upstream_model: str
    endpoint: str = ""
    headers: dict = field(default_factory=dict)
    default_voice: str | None = None

    def public(self):
        return {key: getattr(self, key) for key in ("id", "label", "role", "ready", "capabilities")}


def settings():
    from hermes_constants import get_hermes_home

    path = Path(get_hermes_home()) / "bellpull" / "speech.json"
    try:
        data = json.loads(path.read_text())
    except FileNotFoundError:
        return {}
    if (
        not isinstance(data, dict)
        or set(data) - {"steward", "models", "helper_streaming"}
        or type(data.get("steward", False)) is not bool
        or not isinstance(data.get("models", []), list)
        or len(data.get("models", [])) > 32
    ):
        raise ValueError("Invalid speech catalog settings")
    modes = data.get("helper_streaming", {})
    if (
        not isinstance(modes, dict)
        or set(modes) - {"stt", "tts"}
        or any(type(v) is not bool for v in modes.values())
    ):
        raise ValueError("Invalid helper streaming declaration")
    return data


def http_url(value):
    url = urlsplit(value)
    if (
        url.scheme not in ("http", "https")
        or not url.hostname
        or url.username
        or url.password
        or url.fragment
        or url.query
    ):
        raise ValueError("Expected a host-configured HTTP endpoint")
    return value.rstrip("/")


def capabilities(value, *, streaming=False):
    if not isinstance(value, dict):
        raise ValueError("Invalid model capabilities")
    result = {"streaming": streaming}
    for key in ("max_audio_seconds", "input_sample_rate_hz", "max_text_chars"):
        if key in value:
            if type(value[key]) is not int or value[key] <= 0:
                raise ValueError("Invalid model limit")
            result[key] = value[key]
    if "voices" in value:
        if not isinstance(value["voices"], list) or not all(
            isinstance(v, str) and v for v in value["voices"]
        ):
            raise ValueError("Invalid voice list")
        result["voices"] = value["voices"]
    return result


async def steward_workers():
    binary = shutil.which("moe-steward") or str(Path.home() / ".local/bin/moe-steward")
    proc = await asyncio.create_subprocess_exec(
        binary, "workshop", "speech", stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL
    )
    try:
        stdout, _ = await asyncio.wait_for(proc.communicate(), 6)
    finally:
        if proc.returncode is None:
            try:
                proc.kill()
            except ProcessLookupError:
                pass
            await proc.wait()
    data = json.loads(stdout)
    if proc.returncode or data.get("ok") is not True:
        raise ValueError("Steward speech discovery failed")
    models = {}
    for worker in data["result"]["workers"]:
        role, name = worker["role"], worker["model"]
        if role not in ("stt", "tts"):
            continue
        endpoint = http_url(worker["endpoint"])
        if urlsplit(endpoint).hostname not in ("127.0.0.1", "::1", "localhost"):
            raise ValueError("Expected a loopback Steward ingress")
        model = Model(
            f"steward/{role}/{quote(name, safe='/')}",
            worker.get("label", name),
            role,
            worker["ready"] is True,
            capabilities(worker.get("capabilities", {})),
            name,
            endpoint,
        )
        # Multiple prepared placements can represent the same logical model.
        if model.id not in models or (model.ready and not models[model.id].ready):
            models[model.id] = model
    return list(models.values())


class SpeechCatalog:
    def __init__(self, proxy):
        self.proxy = proxy
        self.lock = asyncio.Lock()
        self.expires = 0
        self.models = {}
        self.unavailable = []

    async def helper_models(self, streaming):
        async with self.proxy.session.get(
            self.proxy.url + "/health",
            headers=self.proxy.headers,
            allow_redirects=False,
            timeout=aiohttp.ClientTimeout(total=3),
        ) as response:
            if response.status != 200:
                raise ValueError("Helper unavailable")
            health = await response.json()
        models = []
        for role in ("stt", "tts"):
            name = health.get(role)
            if not isinstance(name, str) or not name:
                continue
            model = Model(
                f"helper/{role}/{quote(name, safe='/')}",
                name,
                role,
                health.get(role + "_loaded") is True,
                capabilities({}, streaming=health.get(role + "_streaming", streaming.get(role))),
                name,
            )
            models.append(model)
        return models

    async def registered(self, item):
        role, key, name = item["role"], item["id"], item["model"]
        if (
            role not in ("stt", "tts")
            or not re.fullmatch(r"[a-zA-Z0-9._-]{1,80}", key)
            or not isinstance(name, str)
            or not name
        ):
            raise ValueError("Invalid registered speech model")
        base = http_url(item["base_url"])
        label = item.get("label", name)
        if not isinstance(label, str) or not label:
            raise ValueError("Invalid speech model label")
        secret = os.environ.get(item["key_env"]) if item.get("key_env") else None
        headers = {"Authorization": "Bearer " + secret} if secret else {}
        route = "/audio/transcriptions" if role == "stt" else "/audio/speech"
        model = Model(
            f"host/{role}/{key}",
            label,
            role,
            False,
            capabilities(item),
            name,
            base + route,
            headers,
            item.get("default_voice"),
        )
        if item.get("key_env") and not secret:
            return model
        try:
            health_url = http_url(item["health_url"]) if "health_url" in item else base + "/models"
            async with self.proxy.session.get(
                health_url, headers=headers, allow_redirects=False, timeout=aiohttp.ClientTimeout(total=3)
            ) as response:
                if response.status == 200:
                    if "health_url" in item:
                        model.ready = True
                    else:
                        data = await response.json()
                        model.ready = any(m.get("id") == name for m in data["data"])
        except (aiohttp.ClientError, TimeoutError, OSError, KeyError, ValueError, TypeError, AttributeError):
            pass
        return model

    async def snapshot(self):
        async with self.lock:
            if time.monotonic() < self.expires:
                return self.models, self.unavailable
            config = settings()
            sources = {"helper": self.helper_models(config.get("helper_streaming", {}))}
            if config.get("steward"):
                sources["steward"] = steward_workers()

            async def registered_models():
                rows = await asyncio.gather(*(self.registered(i) for i in config.get("models", [])))
                if len({r.id for r in rows}) != len(rows):
                    raise ValueError("Duplicate registered speech model")
                return rows

            sources["host"] = registered_models()
            results = await asyncio.gather(*sources.values(), return_exceptions=True)
            models, unavailable = {}, []
            for source, rows in zip(sources, results):
                if isinstance(rows, BaseException):
                    unavailable.append(source)
                    rows = [
                        replace(m, ready=False) for m in self.models.values() if m.id.startswith(source + "/")
                    ]
                models.update((m.id, m) for m in rows)
            self.models, self.unavailable = models, unavailable
            self.expires = time.monotonic() + 2
            return models, unavailable
