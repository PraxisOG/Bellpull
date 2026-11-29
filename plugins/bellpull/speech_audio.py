"""Translate Bellpull's WAV input and PCM playback contract to the host audio API."""

import asyncio
from array import array
import io
import json
import sys
import wave

import aiohttp
from aiohttp import web

OUTPUT_LIMIT = 32 * 1024 * 1024


def synthesis_audio(wav, playback):
    """Validate the WAV and adapt it to the phone's PCM sink when requested."""
    with wave.open(io.BytesIO(wav)) as source:
        rate, channels, count = source.getframerate(), source.getnchannels(), source.getnframes()
        if (
            source.getsampwidth() != 2
            or channels not in (1, 2)
            or not 8000 <= rate <= 192000
            or not 0 < count <= rate * 180
        ):
            raise ValueError("Unsupported synthesis WAV")
        raw = source.readframes(count)
        if len(raw) != count * channels * 2:
            raise ValueError("Incomplete synthesis WAV")
    if not playback:
        return wav, rate
    if channels == 1 and rate in (24000, 48000):
        return raw, rate
    samples = array("h")
    samples.frombytes(raw)
    if sys.byteorder != "little":
        samples.byteswap()
    if channels == 2:
        samples = array("h", ((samples[i] + samples[i + 1]) // 2 for i in range(0, len(samples), 2)))
    if rate not in (24000, 48000):
        target = 48000
        output = array("h")
        for i in range((len(samples) * target + rate - 1) // rate):
            index, fraction = divmod(i * rate, target)
            a, b = samples[index], samples[min(index + 1, len(samples) - 1)]
            output.append(a + (b - a) * fraction // target)
        samples, rate = output, target
    if sys.byteorder != "little":
        samples.byteswap()
    return samples.tobytes(), rate


async def read_audio(request, limit, model):
    if request.content_length is not None and request.content_length > limit:
        raise web.HTTPRequestEntityTooLarge(max_size=limit, actual_size=request.content_length)
    reader = await request.multipart()
    part = await reader.next()
    if getattr(part, "name", None) != "audio":
        raise ValueError("Expected one multipart audio field")
    data = bytearray()
    while chunk := await part.read_chunk(65536):
        data.extend(chunk)
        if len(data) > limit:
            raise web.HTTPRequestEntityTooLarge(max_size=limit, actual_size=len(data))
    if await reader.next() is not None:
        raise ValueError("Expected one multipart audio field")
    try:
        with wave.open(io.BytesIO(data)) as wav:
            count, rate = wav.getnframes(), wav.getframerate()
            if wav.getsampwidth() != 2 or wav.getnchannels() != 1 or not count or not rate:
                raise ValueError("Expected a mono PCM16 WAV recording")
            required = model.capabilities.get("input_sample_rate_hz")
            if required and rate != required:
                raise ValueError(f"This model requires {required} Hz audio")
            maximum = model.capabilities.get("max_audio_seconds")
            if maximum and count > maximum * rate:
                raise ValueError(f"This model accepts at most {maximum} seconds per recording")
            if count > len(data) // 2 or len(wav.readframes(count)) != 2 * count:
                raise ValueError("Incomplete WAV recording")
    except (EOFError, wave.Error) as exc:
        raise ValueError("Expected a valid WAV recording") from exc
    fields = aiohttp.FormData()
    fields.add_field("model", model.upstream_model)
    fields.add_field("file", bytes(data), filename="speech.wav", content_type="audio/wav")
    return fields


async def bounded_read(response, limit):
    body = bytearray()
    async for chunk in response.content.iter_chunked(65536):
        body.extend(chunk)
        if len(body) > limit:
            raise ValueError("Oversized speech response")
    return bytes(body)


async def audio_api(session, model, timeout, *, playback=False, **kwargs):
    """Each selected request uses only that provider's host-configured credentials."""
    try:
        async with session.post(
            model.endpoint,
            headers=model.headers,
            allow_redirects=False,
            timeout=aiohttp.ClientTimeout(total=timeout),
            **kwargs,
        ) as upstream:
            if upstream.status != 200:
                status = upstream.status if upstream.status in (400, 413, 422, 429, 503, 504) else 502
                headers = (
                    {"Retry-After": upstream.headers["Retry-After"]}
                    if "Retry-After" in upstream.headers
                    else {}
                )
                return web.json_response(
                    {"error": {"message": f"Selected {model.role} provider returned HTTP {upstream.status}"}},
                    status=status,
                    headers=headers,
                )
            if model.role == "stt":
                payload = json.loads(await bounded_read(upstream, 1024**2))
                if not isinstance(payload, dict) or not isinstance(payload.get("text"), str):
                    raise ValueError("Invalid transcription reply")
                return web.json_response(
                    {"text": payload["text"]}, headers={"X-Bellpull-Speech-Model": model.id}
                )
            wav = await bounded_read(upstream, OUTPUT_LIMIT)
        pcm, rate = await asyncio.to_thread(synthesis_audio, wav, playback)
        if not playback:
            return web.Response(
                body=pcm, content_type="audio/wav", headers={"X-Bellpull-Speech-Model": model.id}
            )
        return web.Response(
            body=pcm,
            content_type="audio/pcm",
            headers={
                "X-Audio-Sample-Rate": str(rate),
                "X-Audio-Channels": "1",
                "X-Audio-Format": "pcm_s16le",
                "X-Bellpull-Speech-Model": model.id,
            },
        )
    except TimeoutError:
        return web.json_response({"error": {"message": "Selected speech provider timed out"}}, status=504)
    except (aiohttp.ClientError, OSError):
        return web.json_response({"error": {"message": "Selected speech provider unavailable"}}, status=503)
    except (ValueError, EOFError, wave.Error):
        return web.json_response(
            {"error": {"message": "Selected provider returned invalid speech data"}}, status=502
        )
