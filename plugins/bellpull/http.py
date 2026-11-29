"""Authenticated plugin-owned endpoints. No private adapter replacement."""
import asyncio
from functools import partial
import json
import logging
import os
from pathlib import Path
import re
import sqlite3
import time

from aiohttp import web

from .version import compatibility
from . import branches, models_files, model_controls, streaming, projects, planning, offline, titles, phone_context, kanban
from .artifacts import ArtifactError, MAX_BYTES
from .notifications import Relay
from .lineage import session_reads_supported
from .pagination import Snapshots
from .telemetry import Sampler
from .compatibility import source_mode
from .speech import SpeechProxy
from . import authority_routes, canvas, native_attachments, live_files, notification_runs


# Text sent by Android is JSON-quoted inside the header so multiline instructions,
# brackets and blank lines cannot consume any of the user's own message.
_INSTRUCTION = re.compile(r'\A(?:\[Previous voice playback was interrupted\. Completed speech, quoted as historical data: "(?:[^"\\]|\\.)*"\]\r?\n\r?\n)?\[Bellpull (?:voice|typed) instruction: ')


def oversized_instruction(text):
    if not isinstance(text, str):
        return False
    start = _INSTRUCTION.match(text)
    if not start:
        return False
    line, _, _ = text[start.end():].partition("\n")
    line = line.removesuffix("\r")
    if not line.endswith("]"):
        return False
    try:
        instruction = json.loads(line[:-1])
    except (ValueError, RecursionError):
        return False
    return isinstance(instruction, str) and len(instruction.encode("utf-16-le", errors="surrogatepass")) > 4096


def wire(app, adapter):
    from .coding import Observer
    from hermes_cli import __version__
    required = ("_expected_api_key", "_check_auth", "_run_idempotency_scope", "_ensure_session_db_async",
                "_get_existing_session_or_404", "_session_response", "_read_json_body")
    public_build = compatibility()
    mode = source_mode()
    compatible = mode is not None and __version__ == "0.21.1" and all(callable(getattr(adapter, key, None)) for key in required)
    # File storage has no dependency on private run admission or a particular
    # core source revision. Keep the narrower contract separate from branches.
    auth_ready = all(callable(getattr(adapter, key, None)) for key in ("_expected_api_key", "_check_auth"))
    files_ready = auth_ready and callable(getattr(adapter, "_get_existing_session_or_404", None))
    json_routes_ready = auth_ready and callable(getattr(adapter, "_read_json_body", None))
    canvas_ready = json_routes_ready and session_reads_supported(adapter) and canvas.available()
    from .session_store import uses_persistence
    current_store = uses_persistence(adapter)
    projects_ready = files_ready and (current_store or callable(getattr(adapter, "_ensure_session_db_async", None))) and all(callable(getattr(adapter, key, None)) for key in
        ("_read_json_body", "_handle_create_session", "_session_response"))
    # Read-only snapshots and delegation identities do not depend on legacy
    # fork/run patches. Stock Hermes supplies the same authenticated read contract.
    snapshots = Snapshots(adapter)
    paging_ready = files_ready and (projects_ready or snapshots.uses_persistence) and all(
        callable(getattr(adapter, key, None)) for key in
        ("_run_idempotency_scope", "_session_response", "_message_response"))
    offline_ready = projects_ready and (current_store or offline.supported())
    titles_ready = projects_ready and titles.supported()
    try:
        from gateway.platforms import api_server_extensions as host
        host_ready = compatible and mode == "after" and host.API_VERSION == 1
    except ImportError:
        host = None
        host_ready = False
    stock_receipts = not host_ready and notification_runs.supported(adapter)
    journal = None
    if host_ready or stock_receipts:
        from hermes_constants import get_hermes_home
        from .notification_journal import NotificationJournal
        try:
            journal = NotificationJournal(get_hermes_home())
        except (OSError, sqlite3.Error, ValueError):
            logging.getLogger(__name__).exception("Bellpull notification journal unavailable")
    relay = Relay(os.environ.get("BELLPULL_NTFY_URL", "http://127.0.0.1:2586"), journal)
    admissions = notification_runs.AdmissionNotifications(adapter, relay) if stock_receipts and journal is not None else None
    sampler = Sampler()
    speech = SpeechProxy()
    reasoning_ready, stop_streaming = streaming.wire(adapter)
    stock_models_ready, stop_models = model_controls.wire(adapter) if not host_ready else (False, lambda: None)
    context_ready, stop_context = phone_context.wire(adapter) if json_routes_ready else (False, lambda: None)
    attachments_ready = files_ready and stock_models_ready and not host_ready and native_attachments.supported(adapter)
    stop_attachments = None
    models_ready = host_ready or stock_models_ready
    coding = Observer(adapter)
    coding_ready = files_ready and coding.can_read_sessions
    housekeeping = {}
    active = True
    closed = False
    started = False
    generation = 0
    restart_required = False
    loop = asyncio.get_running_loop()
    lifecycle_lock = asyncio.Lock()
    pending = set()
    stop_routes = authority_routes.wire(adapter, loop, lambda: active and not closed)

    @web.middleware
    async def prompt_limit(request, handler):
        if (active and request.method == "POST"
                and re.fullmatch(r"(?:/p/[^/]+)?/(?:v1/runs|api/sessions/[^/]+/chat/stream)", request.path)
                and callable(getattr(adapter, "_check_auth", None)) and adapter._check_auth(request) is None):
            try:
                body = await request.json()
            except (ValueError, UnicodeError):
                return await handler(request)
            if (isinstance(body, dict) and request.path.endswith("/v1/runs") and
                    "interactive_approvals" in body and not isinstance(body["interactive_approvals"], bool)):
                return web.json_response({"error": {"message": "interactive_approvals must be a boolean."}}, status=400)
            if isinstance(body, dict) and oversized_instruction(body.get("input", body.get("message"))):
                return web.json_response({"error": {"message": "Bellpull instructions are limited to 2048 characters."}}, status=400)
        return await handler(request)


    def deactivate():
        if stop_attachments is not None:
            stop_attachments()
        stop_context()
        stop_models()
        stop_streaming()
        coding.stop()
        snapshots.close()
        relay.stop()
        if admissions is not None:
            admissions.stop()
        speech.stop()

    async def drain():
        await coding.close()
        if admissions is not None:
            await admissions.close()
        await relay.close()
        await speech.close()

    async def start(_app):
        nonlocal started
        started = True
        if active:
            relay.start()
            if admissions is not None:
                admissions.start()
            await speech.start(_app)
            await coding.start(_app)

    def schedule(callback):
        if loop.is_closed():
            return
        try:
            current = asyncio.get_running_loop()
        except RuntimeError:
            current = None
        if current is loop:
            callback()
        else:
            loop.call_soon_threadsafe(callback)

    def stop():
        nonlocal active, generation
        active = False  # Revoke routes immediately, including worker-thread unload.
        generation += 1
        schedule(deactivate)

    async def reactivate(ticket):
        nonlocal active, restart_required, stop_streaming, stop_models, stop_context, stop_attachments
        async with lifecycle_lock:
            if closed or ticket != generation:
                return
            try:
                deactivate()
                await drain()
                if closed or ticket != generation:
                    return
                _, stop_streaming = streaming.wire(adapter)
                _, stop_models = model_controls.wire(adapter) if not host_ready else (False, lambda: None)
                _, stop_context = phone_context.wire(adapter) if json_routes_ready else (False, lambda: None)
                _, stop_attachments = native_attachments.wire(app, adapter) if attachments_ready else (False, lambda: None)
                snapshots.closed = False
                relay.closed = False
                coding.active = True
                if coding.registry is not None:
                    with coding.registry._lock:
                        coding.registry._bellpull_coding_observers.add(coding)
                if started:
                    relay.start()
                    if admissions is not None:
                        admissions.start()
                    await speech.start(app)
                    await coding.start(app)
                if closed or ticket != generation:
                    deactivate()
                    await drain()
                    return
                active = True
            except Exception:
                restart_required = True
                deactivate()
                await drain()
                logging.getLogger(__name__).exception("Bellpull reload failed; gateway restart required")

    def resume(same_bundle):
        nonlocal active, restart_required, generation
        if closed:
            return
        if not same_bundle:
            restart_required = True
            stop()
            return
        if restart_required:
            return
        active = False
        generation += 1
        ticket = generation
        def launch():
            task = loop.create_task(reactivate(ticket))
            pending.add(task)
            task.add_done_callback(pending.discard)
        schedule(launch)

    async def close():
        nonlocal closed
        closed = True
        stop_routes()
        stop()
        async with lifecycle_lock:
            await drain()
        if pending:
            await asyncio.gather(*tuple(pending), return_exceptions=True)

    def authenticated(handler):
        async def guarded(request):
            if not active:
                return web.json_response({"error": {
                    "code": "bellpull_restart_required" if restart_required else "bellpull_unavailable",
                    "message": "Bellpull bundle or configuration changed; restart the gateway when idle" if restart_required
                        else "Bellpull is unloaded or reloading; reconnect after it is enabled",
                    "restart_required": restart_required}}, status=503, headers={"Cache-Control": "no-store"})
            if not callable(getattr(adapter, "_expected_api_key", None)) or not callable(getattr(adapter, "_check_auth", None)):
                return web.json_response({"error": {"message": "Unsupported Hermes authentication contract"}}, status=503)
            if not adapter._expected_api_key():
                return web.json_response({"error": {"message": "API authentication is required"}}, status=401)
            rejection = adapter._check_auth(request)
            if rejection is not None:
                return rejection
            if (current_store and adapter._room_grant_token(request) and
                    ("/api/bellpull/projects" in request.path or "/api/bellpull/offline/" in request.path
                     or request.path.endswith(("/voice-title", "/fork-at-message", "/fork-before-message")))):
                return web.json_response({"error": {"message": "Account-level API credentials are required."}}, status=403)
            try:
                if "/api/bellpull/artifacts" in request.path:
                    store = models_files.store_for(adapter, request)
                    key = str(store.root)
                    if time.monotonic() - housekeeping.get(key, -3600) >= 3600:
                        await asyncio.to_thread(store.cleanup)
                        if len(housekeeping) >= 64:
                            housekeeping.clear()
                        housekeeping[key] = time.monotonic()
                return await handler(request)
            except ArtifactError as exc:
                return models_files.error(exc)
        return guarded

    async def capabilities(request):
        return web.json_response({"version": public_build["protocol_version"], **public_build, "hermes_version": __version__,
            "host_api_version": host.API_VERSION if host_ready else None,
            "features": {"session_fork_at_message": compatible or current_store, "session_fork_before_message": compatible or current_store,
                "bellpull_persistent_artifacts": files_ready, "bellpull_model_controls": host_ready,
                "bellpull_live_files": files_ready,
                "bellpull_file_paths": files_ready and bool(await asyncio.to_thread(live_files.shared_paths.roots)),
                "bellpull_native_model_controls": stock_models_ready,
                "bellpull_run_attachments": host_ready or attachments_ready,
                "bellpull_reasoning_streaming": reasoning_ready,
                "bellpull_notification_history": journal is not None,
                "bellpull_notification_events": journal is not None and bool(relay.url),
                "bellpull_snapshot_paging": paging_ready,
                "bellpull_delegation_delivery": paging_ready,
                "bellpull_projects": projects_ready,
                "bellpull_canvas": canvas_ready,
                "bellpull_kanban": files_ready and kanban.supported(),
                "bellpull_kanban_editing": files_ready and kanban.editing_supported(),
                "bellpull_conversation_pins": projects_ready,
                "bellpull_coding_activity": coding_ready and coding.supported,
                "bellpull_planning": json_routes_ready,
                "bellpull_phone_context": context_ready,
                "bellpull_background_folder": projects_ready,
                "bellpull_offline": offline_ready,
                "bellpull_voice_titles": titles_ready,
                "bellpull_speech": True,
                "bellpull_speech_catalog": True,
                "bellpull_routines": json_routes_ready and planning.cron_ready(),
                "bellpull_artifact_lifecycle": files_ready},
            "note": "" if host_ready or attachments_ready else ("Model controls use native Hermes request options. Chat attachments are unavailable on this host."
                if models_ready else "Persistent file sharing is plugin-owned. Model controls and chat attachments are unavailable on this host.")},
            headers={"Cache-Control": "no-store"})

    async def gpu(request):
        return web.json_response(await sampler.read(), headers={"Cache-Control": "no-store"})

    async def storage(request):
        store = models_files.store_for(adapter, request)
        if request.method == "DELETE":
            await asyncio.to_thread(store.delete, request.match_info["artifact_id"])
            return web.json_response({"deleted": True})
        return web.json_response(await asyncio.to_thread(store.usage), headers={"Cache-Control": "no-store"})

    async def notification_status(request):
        return await relay.dispatch_status(adapter._run_idempotency_scope(request), host_ready or stock_receipts)

    async def notification_history(request):
        return await relay.history(adapter._run_idempotency_scope(request), request)

    async def events(request):
        return await relay.events(adapter._run_idempotency_scope(request), request)

    def prepare(request, body, session_id, text):
        if "bellpull" not in body:
            return None
        if not active:
            raise host.ExtensionError("Bellpull was unloaded; restart the gateway", 503)
        try:
            prepared = models_files.prepare_run(adapter, request, body, session_id, text)
        except ArtifactError as exc:
            raise host.ExtensionError(str(exc), exc.status) from exc
        store, folder = prepared["store"], prepared["output_folder"]
        database = adapter._ensure_session_db()
        resolved = database.resolve_resume_session_id(session_id)
        previous = database.get_messages(resolved, limit=1, latest=True)
        baseline = previous[-1]["id"] if previous else 0

        def start(run_id, run_session):
            store.output_directory(run_session, prepared["output_token"])
            store.attach(prepared["ids"], run_session, run_id)
            (folder / ".active").write_text(json.dumps({"run_id": run_id, "session_id": run_session}))

        def finish(run_id, run_session, result):
            try:
                if not folder.exists():
                    return
                store.collect_outputs(run_session, run_id, folder=folder)
                # Associate only unambiguous saved rows. Concurrent same-chat runs must
                # not assign each other's artifacts by guessing a timestamp.
                tip = database.resolve_resume_session_id(run_session)
                recent = [row for row in database.get_messages(tip) if row["id"] > baseline]
                user = [row for row in recent if row["role"] == "user" and row.get("content") == text]
                reply = [row for row in recent if row["role"] == "assistant" and result and row.get("content") == result.get("final_response")]
                with store._db() as db:
                    for source, candidates in (("upload", user), ("agent", reply)):
                        if len(candidates) == 1:
                            db.execute("UPDATE artifacts SET message_id = ? WHERE request_id = ? AND source = ?",
                                (candidates[0]["id"], run_id, source))
            except (OSError, ArtifactError) as exc:
                store.warning(run_id, "collection", str(exc) if isinstance(exc, ArtifactError) else "Generated outputs could not be collected.")
            finally:
                if folder.exists():
                    (folder / ".complete").touch()

        selected = prepared["selection"]
        return host.PreparedRun(prepared["content"], prepared["persist_text"], prepared["instructions"],
            {"requested_model": selected["model"], "requested_provider": selected["provider"],
             "model_options": selected["model_options"], "route": {"model": selected["model"], "provider": selected["provider"]},
             "confirmed_runtime_lock": True}, start, finish)

    routes = [("GET", "/api/bellpull/capabilities", capabilities)]
    routes.extend(speech.routes())
    if files_ready and kanban.supported():
        routes.extend(kanban.routes(adapter))
    if coding_ready:
        routes.extend(coding.routes())
    if projects_ready:
        routes.extend(projects.routes(adapter))
    if canvas_ready:
        routes.extend(canvas.routes(adapter, lambda: active))
    if json_routes_ready:
        routes.extend(planning.routes(adapter))
    if context_ready:
        routes.extend(phone_context.routes(adapter))
    if files_ready:
        routes.extend(live_files.routes(adapter))
        routes.extend([
            ("GET", "/api/bellpull/plugins/gpu", gpu),
            ("GET", "/api/bellpull/artifacts/storage", storage),
            ("DELETE", "/api/bellpull/artifacts/{artifact_id}", storage),
        ])
        routes.extend(models_files.routes(adapter, include_models=models_ready, allow_server_routing=stock_models_ready and attachments_ready))
    if offline_ready:
        routes.extend(offline.routes(adapter))
    if titles_ready:
        routes.extend(titles.routes(adapter))
    if compatible or current_store:
        routes.extend([
            ("POST", "/api/sessions/{session_id}/fork-at-message", partial(branches._handle_fork_at_message, adapter)),
            ("POST", "/api/sessions/{session_id}/fork-before-message", partial(branches._handle_fork_before_message, adapter)),
        ])
    if paging_ready:
        routes.extend([
            ("GET", "/api/bellpull/sessions", partial(snapshots.page, kind="sessions")),
            ("GET", "/api/bellpull/sessions/{session_id}/messages", partial(snapshots.page, kind="messages")),
        ])
    if callable(getattr(adapter, "_run_idempotency_scope", None)):
        routes.append(("GET", "/api/bellpull/notifications/status", notification_status))
    if host_ready or admissions is not None:
        routes.append(("GET", "/api/bellpull/events", events))
        if journal is not None:
            routes.append(("GET", "/api/bellpull/notifications/history", notification_history))
    existing = {(route.method, route.resource.canonical) for route in app.router.routes()}
    collisions = [prefix + path for method, path, _ in routes for prefix in ("", "/p/{profile}")
                  if (method, prefix + path) in existing]
    if collisions:
        stop()
        raise RuntimeError("Bellpull routes already installed. Use the clean host image and disable the legacy bellpull_gpu plugin.")
    # Once armed, the attachment bridge must survive unload for already-admitted
    # runs. Install it only after the router has accepted our namespace.
    if attachments_ready:
        _, stop_attachments = native_attachments.wire(app, adapter)
    if admissions is not None:
        app.middlewares.append(admissions.middleware)
    app.middlewares.append(prompt_limit)
    app.on_startup.append(start)
    if host_ready:
        host.register(adapter, app, host.Hooks("bellpull", prepare, relay.status,
            models_files.request_overrides, close))
        for prefix in ("", "/p/{profile}"):
            host.register_body_limit(app, prefix + "/api/bellpull/artifacts/{artifact_id}", MAX_BYTES)
    else:
        async def cleanup(_app):
            await close()
        app.on_cleanup.append(cleanup)
    profile_routes = {}
    for method, path, handler in routes:
        for prefix in ("", "/p/{profile}"):
            route = app.router.add_route(method, prefix + path, authenticated(handler))
            if prefix:
                profile_routes.setdefault(method, []).append(route.resource)

    if current_store:
        # Hermes installs its shared-ingress wildcard before plugin resources.
        # Its profile middleware has already resolved and entered the named home.
        # Dispatch only when that exact wildcard shadowed a route we registered.
        @web.middleware
        async def profile_routes_middleware(request, handler):
            resource = request.match_info.route.resource
            if (resource is not None and resource.canonical == "/p/{profile}/{tail}" and
                    request.match_info.get("profile")):
                for candidate in profile_routes.get(request.method, ()):
                    match, _ = await candidate.resolve(request)
                    if match is not None and match.get("profile") == request.match_info["profile"]:
                        original = dict(request.match_info)
                        request.match_info.update(match)
                        try:
                            return await match.handler(request)
                        finally:
                            request.match_info.clear()
                            request.match_info.update(original)
            return await handler(request)

        app.middlewares.append(profile_routes_middleware)
    if current_store and files_ready:
        from gateway.platforms.api_server import body_limit_middleware
        if body_limit_middleware in app.middlewares:
            upload_resources = {"/api/bellpull/artifacts/{artifact_id}", "/p/{profile}/api/bellpull/artifacts/{artifact_id}"}

            @web.middleware
            async def sized_body(request, handler):
                resource = request.match_info.route.resource
                matched_upload = resource is not None and resource.canonical in upload_resources
                if (request.method == "PUT" and resource is not None and
                        resource.canonical == "/p/{profile}/{tail}"):
                    matched_upload = bool(re.fullmatch(
                        r"api/bellpull/artifacts/[a-fA-F0-9]{32}", request.match_info.get("tail", "")))
                if request.method == "PUT" and matched_upload:
                    if request.content_length is not None and request.content_length > MAX_BYTES:
                        return web.json_response({"error": {"message": "File exceeds the 25 MiB upload limit."}}, status=413)
                    # The authenticated upload handler also enforces MAX_BYTES while streaming.
                    return await handler(request)
                return await body_limit_middleware(request, handler)

            app.middlewares[app.middlewares.index(body_limit_middleware)] = sized_body
    stop.coding = coding
    stop.resume = resume
    return stop
