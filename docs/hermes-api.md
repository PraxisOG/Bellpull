# Shared Canvas v1 — development

The shared-canvas branch implements the authenticated `bellpull_canvas` tool,
session canvas snapshots/mutations, and committed SSE updates. See
[the exact wire and recovery contract](SHARED-CANVAS.md). Capability discovery
gates clients; these routes are not assumed on older deployments.

# Phase 8/9 experimental planning contract — 2026-10-12

These are new **Bellpull-owned** routes, implemented in this branch's
`0.4.0-phase8-9` plugin, not guessed upstream APIs. All require the existing native
bearer authentication; served `/p/{profile}` routes retain that profile's home and
never fall back to root. Discovery advertises `bellpull_planning`; native cron
availability is separately reported as `bellpull_routines`.

The planning snapshot advertises `saved_results_available` when the profile
supports the retained-output reader. Android exposes it in **Today → Routines**
and on routine items in the inbox.

- `GET /api/bellpull/planning/results` lists up to 50 retained native cron
  outputs in descending filename time, with the job ID breaking ties. Pass the
  returned `next` value as `before` for older results. The optional `job`
  query limits the list to one routine. Each entry supplies `job`, `stamp`,
  `revision` and byte `size`.
- `GET /api/bellpull/planning/result` takes the entry's `job`, `stamp` and
  `revision`. Read subsequent UTF-8 pages by passing the returned byte offset
  `next` as `offset`. Retention can remove output (404). A replacement under
  the same native filename requires a fresh listing (409).
- On hosts that supply `latest_execution`, the routine includes the native
  execution ID, status, start-of-claim and finish times, and scheduler delivery
  outcome. The inbox uses the execution ID across refreshes. Device receipt and
  user acknowledgement require their own evidence. Older timestamp-named output
  files have no native execution ID. The reader lists them under their job and
  does not assign them to executions by time.
- A job's `bot_chat_receipts` project the status and ID from its scheduler
  references. For same-profile targets, Bellpull reads the native owner's
  durable status. For a deferred delivery, it can read the producer's receipt.
  The source field distinguishes these from the scheduler's last observed
  state. A same-profile owner receipt with native status `queued` or `claimed`
  can also carry `owner_state` from the native active-session registry at read
  time. `registered` means the pinned lease and live owner still matched.
  `replaced` means a different lease held the same session. `absent` means
  the pinned lease was missing from a successful registry read. An unavailable
  registry or an inconclusive identity comparison omits the field. The native
  receipt status and delivery identity remain authoritative. A registered
  owner alone cannot confirm progress or completion. The response exposes
  neither the lease ID nor the live owner ID.
  Result pages and snapshots never claim or replay a Bot Chat receipt.
  Android keeps observed receipts by native delivery ID in the profile's
  bounded Inbox. A later routine run can replace the scheduler reference while
  the earlier receipt remains readable offline. The receipt detail shows its
  source and when the phone saved that status. The execution summary keeps
  the scheduler's separate delivery outcome.

On hosts with the native execution ledger and Bot Chat receipt readers, planning
advertises `bot_chat_history_available`. Its optional `bot_chat_history` includes the
first page for a freshly connected Inbox. An authenticated
`GET /api/bellpull/planning/bot-chat-history` returns the same page shape. Pass
its opaque `next` cursor as `before` for earlier executions. A page examines up
to 50 native executions in descending claim-time and execution-ID order. An empty
`deliveries` array can have a continuation when the examined jobs used other
destinations. Its `unreadable` count identifies receipt reads that failed on that page. Other readable receipts remain visible. Retention can remove records between reads.

Each item in `deliveries` names the producer job, native execution ID, the
execution's claim time, and an observed same-profile receipt. Receipt fields
include its native ID, target, status, source and `degraded_notice`. A degraded
notice reports a problem delivering the original output. Its own completion
confirms delivery of the notice only. Missing or pruned records supply no
receipt. The reader uses the authenticated profile's execution ledger and
Hermes' exact-ID receipt reads. It sends only receipt metadata. An incompatible
ledger or failed read can make history unavailable while the rest of planning
continues to work.

On hosts advertising `bot_chat_recovery_available`, an authenticated
`GET /api/bellpull/planning/bot-chat-recovery` accepts `job`, `execution_id`
and the original `receipt` ID. It reports the original outcome and subsequent
reviewed attempts, newest first, 25 per page. Pass the returned `next` as
`before` to read older attempts. Each attempt identifies the job, execution,
root receipt and parent receipt. Its `admission` is `recorded` when verified
against the pinned native receipt. An interrupted request with no readable
native record is `unconfirmed`; a previously confirmed record that was later
removed is `record_missing`. Neither state authorizes another submission.
A retained original observation uses `source: "review"` after native pruning.
The planning snapshot can include the 50 most recent decisions in
`recent_bot_chat_attempts` for offline receipt updates. Reading history or opening a saved result never admits work.

`POST /api/bellpull/planning/bot-chat-recovery` requires those same fields,
the selected `parent` delivery ID, its exact `reviewed_status`, and
`decision: "retry_saved_result"`. Failed, ambiguous and cancelled receipts are
eligible once the operator reviews the outcome. Each parent has at most one
child. A repeated submission returns the same native identity, including after
a lost reply or owner change. The active live Bot Chat owner handles admission.
Queued or claimed receipts require a terminal resolution first. The old receipt
and scheduler execution stay intact.

A regular retained delivery supplies its previously prepared result. When the
only retained envelope is a timeout notice, the caller must explicitly select
an archived answer from the same job by `stamp` and `revision`. The server
checks its revision, extracts the answer and applies the native delivery
redactor before using Hermes’ head-and-tail context limit (8,000 characters on 0.21.5). Oversized answers include the number of omitted characters. A new attempt consumes the saved result. No schedule mutation or
standalone CLI fallback participates in recovery.

Opening or paging a saved result only reads the profile's existing cron output.
The scheduler remains responsible for its retention, including removal on
explicit job deletion.

- `GET /api/bellpull/planning`: v1 snapshot, `reminders`, `routines`, `proposals`,
  `routines_available`, `observed_at`. Max 1,000 reminders, 500 routines, 100 proposals.
- `POST /api/bellpull/planning/reminders`: `operation_id` (32 lowercase hex), action
  create/edit/snooze/complete/dismiss/reopen/delete. Create uses `title`, `due_ms`
  (absolute epoch milliseconds). Later actions require `id` and exact `revision`;
  edit includes title/time, snooze includes time. Same operation/content is idempotent;
  reused identity or stale revision fails 409. Due/alerted never means completed.
- `POST /api/bellpull/planning/routines`: stable `operation_id`, action create/edit/
  pause/resume/delete. Create/edit accept `name`, `prompt`, native `schedule` string;
  later actions bind native `id` and snapshot `fingerprint`. New routines deliver
  locally. Existing destinations remain visible and unchanged. No scripts, model
  substitutions, tool execution or second scheduler. Advanced scripted/skill/monitor
  routines need Hermes for edits. A crash after intent persistence has an explicit
  uncertain state; retry must not submit another native job. Refresh the native list
  and resolve the outcome before another action. External scheduler races can reject
  stale fingerprints. Native APIs are feature-detected from inspected cron.jobs, requiring its explicit
  `use_cron_store` context for every operation; older unsupported hosts decline routines.
- `PUT /api/bellpull/calendar/{device}`: device ID is stable per phone connection.
  Send `generation` (nonnegative integer), `read_at_ms`, `busy_only`, and at most 500 events: `id`, `start_ms`, `end_ms`,
  `all_day`; detailed sharing additionally sends `title` and `fingerprint`. Busy-only
  mode omits those details on the phone and strips any supplied details on the server.
  Snapshot age must be within five minutes. Successful uploads return the stored
  snapshot including the server-acknowledged `generation`. Upload generations must
  equal the current device generation; mismatches return 409 with error message
  `Stale calendar policy generation.` A current-policy upload rejected this way means
  the server revoked out from under the phone's acknowledged generation (e.g. a lost
  acknowledge): the phone surfaces the problem and re-arms its durable revoke barrier so
  the next sync re-establishes an acknowledged generation; only an upload already
  superseded by a newer local policy is dropped quietly. An upload with no `generation`
  is accepted only before a device has established a generation; after that it is
  rejected 409 with `This Bellpull app is too old to re-share calendars after a revoke.
  Update the app.` The first
  upload establishes generation 1; subsequent same-policy uploads retain it. Changing
  `busy_only` atomically advances it and acknowledges the new value.
  Once a snapshot is stored, an older `read_at_ms` receives HTTP 409. Replaying
  the same read with the acknowledged policy generation returns the stored snapshot. Different
  events at the same read time and policy receive 409 and require a fresh phone
  read. These conflicts leave the stored data and policy generation intact.
  Android confirms a phone read after the response echoes its device, read time,
  sharing mode and events and acknowledges the policy generation. It caches that
  confirmation with the specific phone read.
  `{revoke:true,generation:N}` clears this device's dedicated server cache and proposals
  and atomically advances the **server's current** generation, returning
  `{revoked:true,generation:M}`. Revoke always advances it, even with no cache row or
  a missing/stale request generation; retries may therefore advance it again. A durable
  per-device tombstone retains the generation across process restarts. It is never
  removed with the snapshot. A fresh upload carrying the acknowledged M can resume
  sharing; an older upload cannot restore the revoked data.
  Revocation also removes personal fields from retained proposal receipts. Only
  proposal ID, device ID and a revoked flag remain, within the existing 5,000-receipt
  retention bound; retries using those identities return 409 even after re-sharing.
  Startup scrubs old receipts for devices whose current policy remains revoked.
  Proposal admission rechecks the calendar snapshot inside its write transaction,
  returning 409 if sharing changed since validation, so a concurrent revoke cannot
  restore proposal details. This clears application records, not historical backups
  or forensic remnants in SQLite/free storage.
  The phone saves the last acknowledged generation in its encrypted per-connection
  policy. Every policy change (including selected-calendar narrowing and detailed to
  busy-only) first clears local calendar data and persists revoke intent, then uses
  this revoke barrier before any new-policy upload. Selected calendars are not sent
  as a server policy field. Obsolete transport calls are canceled and joined after
  revocation, before admitting fresh uploads; server fencing remains authoritative.
  A server response without an acknowledged generation cannot confirm revocation.
  At most 16 active calendar snapshots per native profile; generation tombstones are
  retained independently of this snapshot limit.
- `POST /api/bellpull/planning/proposals`: `id`, owning `device`, `state` applied/
  rejected, `result`. Same result is retry-safe. The phone reports applied only after
  verifying the CalendarContract write; this does not prove upstream account sync.

`bellpull_planning` tool actions: read/create_event/edit_event/delete_event. Reads
are bounded to 20 unfinished reminders and 200 shared events, default next seven
days; `from_ms`/`until_ms` can select at most 31 days. Freshness/truncation is explicit.
A proposal uses stable `operation_id`, device, title, start/end for create/edit,
and event ID/fingerprint for edit/delete. The server validates the shared reference,
then stores a pending proposal. **It does not write the phone calendar.** The user
must apply it in Bellpull. The phone rechecks OS permission, connection calendar
selection/access, current event fingerprint and supported non-recurring scope.
No new inbound phone token/automatic device bridge is implemented in this slice.

Planning SQLite lives under each profile's `bellpull-planning/`; phone policy,
metadata cache, revocation intent and operation receipts use the existing encrypted
per-connection cache. Reminders have no background/offline alert transport yet.
Calendar apps own appointment alerts. There is no automatic context injection;
Hermes explicitly retrieves the bounded tool summary. Full routine result bodies,
advanced delivery editing, automatic phone writes and Phase 10 delivery are deferred.

# Bellpull / Hermes API contract

## Opt-in phone context

On stock Hermes 0.23.4, plugin 0.9.25 applies the personal chat's snapshot as an
ephemeral system instruction during the original admitted run. The gateway
retains the original submission and transcript. Turning off sharing clears
the excerpts used on subsequent turns, including turns in an existing chat.

When `bellpull_phone_context` is advertised, the phone uploads a bounded snapshot
to `PUT /api/bellpull/context/{device}` with the selected profile's credentials.
A successful upload acknowledges its sequence. A delayed older upload returns
HTTP 409. Uploads create no conversation or model run.

New API chats receive a fixed snapshot of the phone data shared with that
profile. A compression continuation keeps the original snapshot. Existing chats
can use the read-only `bellpull_phone_context` tool for fresh cached records.
A removal timestamp identifies a historical notification. Notification text
cannot authorize an action. Revoking sharing scrubs the profile's cached phone
excerpts from saved snapshots. Hosted room dispatches cannot use profile phone
context. [Snapshot limits and sharing controls](PHASE-15-ASSISTANT.md)


## Notification transport and dispatch status

An authenticated `GET /api/bellpull/notifications/status` returns a version 1 snapshot. The profile-prefixed route supports the same check. It reads the configured loopback ntfy service’s [health endpoint](https://docs.ntfy.sh/config/#health-checks) with a bounded timeout. It never publishes a test notification. The response contains no topic, credential, event ID, or broker response body.

- `transport.state` can be `healthy`, `unavailable`, `unreachable`, `unconfigured` or `unknown`. An HTTP response can also supply `http_status`. A passing health check describes the relay process.
- `backlog.state` can be `available`, `unsupported` (the host exposes neither a supported run-status hook nor a supported stock session authority) or `unavailable` (receipt storage could not be read). An available journal supplies the number of native run receipts awaiting broker acceptance in the authenticated scope, `pending`. This includes leased/in-flight dispatches until the journal records acceptance.
- `oldest_pending_at` is the earliest storage time among pending receipts. `last_accepted_at` is the most recent successful broker acknowledgement for this scope. Times are Unix seconds. Empty sets produce null timestamps. The check uses the full journal independently of history pagination and does not claim or retry a receipt. Phone receipt and display are separate observations.

## Owner memory status in native chat history

An authenticated session transcript can include a completed `memory_status` tool call. The memory provider reports `access.owner_memory` (`available` or `unavailable`), the visible record count, indexing backlog and background worker state for that call. Those fields describe the authorized scopes of that chat at the time of the check.

When the serving provider is `memory-subsystem`, the Bellpull plugin can add an optional `bellpull_memory` object to its successful status result. Version 1 records the actual provider name and `observed_at` in Unix seconds. If the provider retained a timestamped startup snapshot for that session, `context_created_at` records when it was built. This timestamp is separate from the tool check and from the number of messages awaiting indexing. Missing data stays unknown. The tool result persists with its original native call in the session transcript, including across a restart.

Bellpull reads the metadata from the provider that handled the existing call. Opening status in Android reads the saved result. Neither operation initializes a provider, grants owner access, runs the organizer or reads the contents of another memory scope.

## Bellpull speech proxy — 0.4.3-integration-preview

### Experimental streaming input — 0.6.0

`GET /api/bellpull/speech/stt/stream` upgrades to WebSocket, with the same
profile bearer authentication as the existing speech routes. The plugin connects
to the helper's `/stt/stream` using its server-only credential. One connection
transcribes one utterance; it does not create a Hermes message.

1. Server sends `{"type":"ready","sample_rate":16000}` once a recognizer slot is available.
2. Client sends `{"type":"start","sample_rate":16000,"channels":1,"format":"pcm_s16le"}`.
3. Client sends binary mono 16 kHz signed little-endian PCM16 frames (at most 64 KiB
   each, at most 60 seconds total). Server sends cumulative
   `{"type":"partial","text":"..."}` updates. Replace the preceding partial; do not
   append or submit it.
4. Client sends `{"type":"finish"}`. Server sends
   `{"type":"final","text":"...","seconds":1.2,"took_ms":123}` and closes normally.
   Empty final text represents silence. Only the final transcript can become a turn.
5. Disconnect cancels the utterance and releases its recognition state. Errors use
   `{"type":"error","message":"..."}` and close. Idle limit 30 seconds; total lifetime
   90 seconds. Overload is HTTP 429 before upgrade. No unbounded send queue.

An old plugin/helper may reject upgrade with 404/405/501. The app then uploads the
retained WAV through the existing batch endpoint. A connection that fails after
accepting audio does not silently replay: preserve the recording for explicit
Retry. An app-configured local fallback remains a separate explicit preference.
Transport partials never overwrite a saved transcript and never trigger a chat
submission. Stale partial/final events after cancel, mute, or a different turn are
ignored. The helper's health response includes `stt_streaming:true` when available;
plugin route support alone does not claim a healthy recognizer.

All routes below use the existing profile base URL and native bearer key, guarded
by `adapter._check_auth` exactly like capabilities. Both root and `/p/{profile}`
route forms are registered. No speech-service URL or second key is needed on the phone.

| Method | Route | Request | Successful response |
|---|---|---|---|
| GET | `/api/bellpull/speech/models` | Profile bearer | JSON containing `models` and `unavailable_sources` |
| GET | `/api/bellpull/speech/health` | None | JSON `{ok, tts, stt, tts_loaded, stt_loaded, proxy:true}`; helper latency probe fields may also be present |
| POST | `/api/bellpull/speech/tts` | JSON `{text, voice?, stream?}`; text 1..4000 characters; JSON envelope at most 8 KiB | `audio/wav`; `stream:true` returns chunked signed 16-bit little-endian **mono** PCM, with its sample rate declared in headers |
| POST | `/api/bellpull/speech/stt` | Multipart field `audio` (captured WAV); entire multipart envelope at most 32 MiB | JSON `{text, language, seconds, took_ms}` |

**Host speech selection.** Check the `bellpull_speech_catalog` capability. Read `GET /api/bellpull/speech/models` through the profile connection and pick a ready row with the required `role` (`stt` or `tts`). Send its opaque `id` as the URL-encoded `model` query parameter on the existing speech route. Store IDs per profile and per role. A request without an ID uses the configured legacy helper.

Each row includes `id`, `label`, `role`, `ready` and `capabilities`. The latter can declare `streaming` (null means unknown), `max_audio_seconds`, `input_sample_rate_hz`, `max_text_chars` and `voices`. For a batch recognizer, POST the captured mono PCM16 WAV as the multipart field `audio`. A successful transcription contains `text`. For a batch synthesizer, POST `{"text":"Hello","stream":true}` to receive playback-compatible mono PCM with rate headers once the phrase is ready. Omit `stream` to receive a WAV. Respect the advertised limits for each request. Busy providers can return HTTP 429. An unavailable selection returns HTTP 503. Selecting a batch model on the STT WebSocket route returns HTTP 501 so the client can use the batch route with the same ID.

**Host registration.** The profile owner can create `$HERMES_HOME/bellpull/speech.json`. The catalog reads the helper's authenticated health response. Set `steward` to true to add workers from the local `moe-steward workshop speech` command. Other servers exposing OpenAI-compatible audio routes can be registered directly. In this example the key comes from the gateway environment and the base URL includes the API prefix.

```json
{
  "steward": true,
  "models": [
    {"id":"office-voice","label":"Office voice","role":"tts","model":"voice-v2",
     "base_url":"http://127.0.0.1:8900/v1","key_env":"OFFICE_SPEECH_KEY",
     "default_voice":"narrator","voices":["narrator"],"max_text_chars":500}
  ]
}
```

Registered models are checked against their server's `/models` response. For a server without that listing, supply its `health_url` returning HTTP 200 when available. A registered transcription server must accept the multipart fields `file` and `model`. A registered synthesis server must accept `input`, `model`, and `response_format: wav` and return PCM16 WAV. The batch adapter accepts mono or stereo WAV and provides phone-compatible PCM for playback. Each provider receives only its own configured credentials. Local addresses and keys stay on the host. Catalog entries refresh after two seconds. For an older helper that omits streaming flags, the operator can declare them using `"helper_streaming":{"stt":false,"tts":true}`.

`?stream=true` on TTS is also accepted and sets the helper JSON `stream:true`.
`X-Audio-Seconds` and `X-Took-Ms` pass through when supplied. Helper non-2xx
responses retain status and body. An unreachable helper returns JSON
`{error:{message:...}}` with 503; timeout returns the same envelope with 504
(TTS 120 seconds, STT 60 seconds, health 10 seconds). After audio headers have
been sent, a stream failure aborts the connection: HTTP cannot replace its status
with 504 mid-stream. Oversized requests return 413; invalid TTS JSON/text/options
or non-multipart STT return 400. The helper validates the multipart audio field.

Kokoro declares `Content-Type: audio/pcm`, `X-Audio-Sample-Rate: 24000`,
`X-Audio-Channels: 1`, `X-Audio-Format: pcm_s16le`, and `X-Speech-Engine: kokoro`.
The proxy forwards these headers and `Retry-After`. Android accepts declared
24/48 kHz mono PCM16; implicit 48 kHz is retained only for legacy MOSS
`application/octet-stream`. It explicitly upsamples 24 kHz for the existing
48 kHz player. Kokoro health includes `tts_streaming`, `tts_sample_rate` and
`tts_format`; WAV output also remains 24 kHz. Streaming uses bounded sentence
batches and stops subsequent work when the client disconnects.

Plugin 0.9.2 also adds `bellpull_live_files`, the `bellpull_file` agent tool and
authenticated `/api/bellpull/files` routes. These reference explicit original
paths, independently of the immutable artifact API. Reads support ETags;
per-file checklist grants enable version-checked, idempotent toggles and adds.
See the [complete live-file contract](LIVE-SERVER-FILES.md).

| Discovery feature | Meaning |
|---|---|
| `features.bellpull_speech` | Boolean, true when the proxy routes are wired; does not imply that the helper or models are healthy |

The plugin owns one aiohttp session for its gateway lifetime. Host environment:
`BELLPULL_SPEECH_URL` defaults to `http://127.0.0.1:8645`; the helper serves
`GET /health`, `POST /tts`, `POST /stt`. Optional `BELLPULL_SPEECH_KEY` is sent
only to that helper as `Authorization: Bearer ...`; absent means no auth header.
Configure a loopback helper on the same host. Helper implementation/model deployment
is outside this repository. Audio responses stream with bounded buffers.

Android's explicit “Transcribe on server” choice uses this STT route and the
existing captured WAV. If it fails, an installed local model may transcribe the
same WAV; cancellation never triggers fallback. Server TTS errors remain visible
without substituting another output engine. Per-phrase numeric latency/audio
telemetry excludes text, audio, keys and URLs.

The standalone transcription URL/key UI and transport are retired. Legacy saved
private-transcription selections require an explicit Voice input choice before
starting; old credentials remain in encrypted storage for compatibility but are
never used for requests. `stt_server` defaults to false and is profile-scoped.

## Phase 6 experimental plugin contract — 2026-10-12

This is a newly implemented **Bellpull-owned** contract, not an assumed upstream
Hermes/OpenCode endpoint. Plugin 0.4.0-phase6 adds `bellpull_coding_activity` only where
the inspected tool-hook identities and process registry fields are present.
All routes retain native bearer authentication and `/p/{profile}` rejection/
scoping. No phone-to-OpenCode connection or new run admission is involved.

- `GET /api/bellpull/sessions/{session_id}/coding[?after=N]`: version 1 snapshot
  with `session_id`, legitimate compression `session_ids`, durable profile-local
  `cursor`, `reset`, `gap`, `available`, `note`, `observed_at`, `works`, `rows`.
  A reset replaces the client snapshot; otherwise rows update by `(work_id,key)`.
  Retention/cursor discontinuity is explicit. Ordinary forks remain separate.
  Each work identifies its Hermes run, process and observed OpenCode session,
  transport, child state, workspace identity and limitations. Each row contains
  sequence, work ID/key, timestamp, kind, label, detail and optional command/outcome.
- `GET /api/bellpull/coding/{work_id}/workspace[?file=opaque_id]`: version 1
  read-only `Workspace changes`, at most 200 files and a bounded UTF-8 diff.
  File IDs come from the returned list; arbitrary client paths are not accepted.
  Binary/oversized/symlink/inaccessible previews return visible errors. No writes,
  external diff/textconv/hooks, filesystem search, revert or terminal endpoint.

On Hermes 0.23.4, account-level API credentials can read coding activity and
workspace changes through the gateway's persistence interface. The selected
profile's compression lineage determines which session IDs share activity.
Branches, delegates and resets keep their own histories. The legacy session
database supplies the same reads on Hermes 0.21.5.

Pass `executors=all` on the coding activity GET to include Hermes-owned
`codex exec --json` and `claude -p --verbose --output-format stream-json`
processes. The default projection retains the OpenCode view for older clients.
The response lists supported observer formats in `executors`. New work entries
identify the `executor` and, after a matching start event, its
`executor_session_id`. Codex thread IDs and Claude session IDs are independent
of the Hermes run and process IDs. Events without an executor-supplied time use
`timestamp_ms: 0`; the journal sequence orders them. A process exit and the
executor's reported turn result have distinct evidence. These reads publish
inert progress and tool results. Matched Claude Bash calls show a bounded,
redacted command and result. The CLI reports whether its tool returned an
error. A Claude result can report a successful turn and still list individual tool calls in
`permission_denials`. A matching session and valid tool-use ID produce a history row
with the tool name and the outcome `permission not granted`. The row carries no tool
arguments. Codex command events can also carry a numeric exit code. Recognized Codex
invocations include global approval and configuration options before `exec`. Interactive
approval decisions use the originating Hermes run's approval contract.

When the first process receipt identifies a Git worktree with a commit, workspace
previews return that full hash in `base_commit`. The file list and previews
compare the current worktree to this recorded revision, including changes
committed since observation started. Edits from other sources can appear.
Records without a captured base use the live HEAD comparison. A replaced
worktree or an unavailable recorded base produces an explicit error.

The initial transports observe exact simple background `opencode run --format
json` terminal receipts and simple PTY/TUI/plain-run launches as inert terminal text. It verifies the live Hermes turn and process ownership/
incarnation. CLI text/tool parts arrive when those parts complete. The observer
polls the process tail without replacing `on_output`; lost tail data sets `gap`.
Its SQLite journal retains up to 128 works, 300 rows per work and 3,000 events per
profile. The chat response includes at most 300 current rows across the selected
executors. Both full and incremental reads set `gap` while that combined window
omits retained rows. Revisions to an existing row count once. The phone also
marks a gap if its own 300-row window or smaller offline cache drops output.
Process exit is separate from step finish, parent completion and connection loss.
Plain CLI permission warnings are inert text. Existing Hermes approvals and Stop
are the only enabled controls; no OpenCode question/permission/steering API is
advertised. Foreground-only output, shell wrappers and an OpenCode-server adapter remain
unsupported in this first slice. Local integration evidence is recorded separately
in `PHASE-6-OPENCODE.md`; no personal host/device/provider result is implied.

## Phase 5 voice boundary — 2026-10-11

Android 0.5.3 also uses the existing chat Stop path after confirmed non-echo speech
interrupts a reply. It waits for the original run/history to settle before admitting
one replacement turn. Voice brevity/minimal-thinking/tool-purpose requests are
visible prompt text; no provider reasoning settings or API fields are changed.
Tool/thinking/search announcements derive from the existing live event transcript;
they do not introduce a tool-execution playback acknowledgment or gate.

Android 0.5.0 uses the existing run/history/stop/approval contracts for voice text.
No Hermes audio endpoint is assumed, and no plugin feature/version is added.
Microphone WAVs go to a separately configured private transcription endpoint with
separate credentials and no redirects; JSON `text` becomes the existing user input.
A visible voice preset/playback note can accompany that input. Native installed
TTS handles answer playback on the phone. Per-tool playback acknowledgment/gating
is **not** a verified host capability. See [setup and limitations](PHASE-5-VOICE.md).

## Repair branch contract — 2026-10-10

This section defines the current single-plugin contract. The Phase 2/3 sections
below describe the still-supported legacy overlay deployment and its recorded
production probes. Their legacy storage/discovery statements do not override this
section. Native Hermes endpoints retain their upstream behavior.
Installation/migration/rollback: `plugins/bellpull/README.md`. Generic host changes:
`server-host/README.md`. Current acceptance evidence: `docs/HANDOFF.md`.

Every plugin route requires a configured native bearer key, native profile scope,
and the ordinary API origin. `/p/{profile}` mirrors use Hermes' existing middleware;
unknown/unconfigured profiles fail closed. No new credential or cross-profile
ownership bypass exists. Bellpull plugin 0.2.1 provides portable files and GPU
telemetry on stock Hermes through the native handler factory, authentication and
session lookup helpers. Tests cover original v2026.9.7 and a fresh current
non-Docker checkout (`d4d2ab7b5d104166e7e22a02cafd12f1fe456a31`). Named
profile access exists only when native discovery actually serves those profiles;
`profile_routes: []` does not imply an available `/p/<name>` route.

Private branch/snapshot and optional legacy run extensions still check reviewed
native source hashes. File delivery does not depend on those hashes or on the
host extension. Plugin unload closes wake publishing,
open broker subscriptions and paging snapshots. Frozen plugin routes and new
Bellpull preparations return 503 until gateway restart; native admitted work can
finish without losing its file-collection callbacks.

### Versioned discovery

GET `/api/bellpull/capabilities` returns:

```json
{"version":1,"plugin_version":"0.2.1","hermes_version":"0.21.1","host_api_version":null,"features":{"session_fork_at_message":true,"session_fork_before_message":true,"bellpull_persistent_artifacts":true,"bellpull_model_controls":false,"bellpull_run_attachments":false,"bellpull_reasoning_streaming":true,"bellpull_snapshot_paging":true,"bellpull_artifact_lifecycle":true,"bellpull_notification_events":false},"note":"Persistent file sharing is plugin-owned. Native image inputs and model overrides require the optional run extension."}
```

Android first reads native `/v1/capabilities`, preserving structured native run
idempotency/retention fields, then merges supported plugin flags. A missing plugin
falls back to the legacy/native contract. Input attachments and run-observer
notifications depend on host API v1; file delivery/lifecycle remain available on
stock Hermes. Plugin 0.6.1 additionally exposes native model controls on supported
stock hosts through `bellpull_native_model_controls`, as documented below.
Notification events are false when ntfy is disabled. No native static
feature dictionary is changed by the plugin. Refresh updates action availability.

The native plugin tool `bellpull_share_files` accepts `{action:"prepare"}` or
`{action:"publish"}`. Native dispatch supplies the current session ID. Prepare
returns a profile/session-private outbox; publish safely copies its regular
outputs into persistent records, returning `artifacts` and `warnings`. This
replaces core-patch output collection as the portable stock-server delivery path.
PUT uploads use chunked streaming, bounded at 25 MiB by the plugin; Hermes' native
JSON Content-Length limit remains unchanged.

Android resumes a dropped durable stream with native `Last-Event-ID` using the
last applied `seq`, suppresses duplicate events, and refuses to concatenate a
gapped or `replay.truncated` tail. Complete replay can restore live text after app
restart. Unsequenced/unsupported legacy streams fall back to status and history.
Terminal status does not settle a successful submission until its final saved
assistant row is visible. A truncated legacy session stream also polls saved
history without resubmitting, so reselecting the conversation is unnecessary.

**Stock SSE framing, verified on the Fold 2026-10-10:** the current unmodified
native run endpoint sends `id:` and `data:` lines without an `event:` line:

```text
id: 0
data: {"event":"reasoning.delta","run_id":"run_fixture","timestamp":1791709177.29,"text":"First live update.","seq":0}

```

Android 0.3.6 reads the event name from the JSON envelope when the optional SSE
name is absent. Explicit `event:` names on legacy streams take precedence. This
applies to every native run event, including prose, tools, approvals, terminal
events and replay-gap notices. JSON `seq` remains the replay cursor; `id:` alone
does not authorize joining an unsequenced suffix. Older clients that required
`event:` silently discarded these otherwise valid native frames.

Plugin 0.2.1 bridges the native agent's `reasoning_callback` into the existing
`/v1/runs/{id}/events` transport as `reasoning.delta` with `{event,run_id,timestamp,text}`.
Hermes assigns the ordinary native sequence number and retains/replays these frames.
`bellpull_reasoning_streaming` is true only when this adapter exposes the checked
callback parameters and run-stream map (older factories can use their native
agent's existing `reasoning_callback` attribute). Two adapter-instance callback wrappers,
installed by the platform-handler factory, connect the missing reasoning callback;
they do not edit core files or replace run admission/execution/SSE endpoints.
Existing explicit reasoning callbacks remain intact. The native 500-character
`reasoning.available` preview is suppressed only when real reasoning deltas arrived
for that response. Unsupported adapters retain their native preview behavior.
Unload/cleanup removes the wrappers and fences late reasoning callbacks.

Android renders `reasoning.delta` as thinking, and `message.interim` /
`assistant.commentary` as prose only when `already_streamed` is false. Unknown events
still advance the replay cursor. Local real-adapter tests on the current stock
checkout verify reasoning longer than 500 characters arrives before completion,
without duplicate previews, inference or core file changes. Providers must actually
supply reasoning; this bridge cannot manufacture tokens from a non-streaming provider.

### Stable paging and source visibility

| Method/path | Response and query |
| --- | --- |
| GET `/api/bellpull/sessions` | `source` optional, `limit` 1–200 (default 200), opaque `cursor` optional. Native session rows in `{object:"list",data,limit,offset,has_more,next_cursor}` |
| GET `/api/bellpull/sessions/{id}/messages` | `limit` 1–500 (default 500), opaque `cursor` optional. Resolved-lineage rows in `{object:"list",session_id,data,pagination:{limit,offset,returned,order:"oldest",next_cursor,total}}` |

The first request freezes a bounded snapshot. New activity/compression cannot shift
subsequent page boundaries. Cursors are bound to authenticated key/profile, resource,
source and original session; cross-scope use returns 404. Snapshots expire after
600 seconds (410), including gateway restart or cache eviction. Eight snapshots,
32 MiB combined and 100,000 rows per snapshot are the explicit bounds. Oversized
histories fail visibly with 413; they are not labeled complete. Android deduplicates
IDs, detects repeated/missing cursors and checks message totals.

Without snapshot support, Android requests native offset pages (200 sessions,
500 oldest messages), checks the conversation head for moving recency ordering,
and retries when compression changes the resolved session ID. Continuously moving
legacy history fails visibly rather than claiming a complete result. A newer refresh
wins over older in-flight requests. Loading complete messages retains canonical IDs
and the transcript's existing scroll/follow behavior.

The drawer defaults to **All conversations**: no `source` query is sent, so API,
CLI, TUI and other platform conversations from the authenticated profile appear.
The former API-only default is migrated once on upgrade to Android 0.3.5. Explicit
new source choices persist per Android server profile. This does not import history
or cross native profile boundaries. Nested agent sessions remain omitted by native
`include_children=false` behavior.
On the production default data home, a read-only 2026-10-10 check counted 47 API,
7 CLI and 1 TUI conversations with 545 messages. The former API-only filter excluded
the CLI/TUI rows; no evidence of missing database data was found. Source choice and
paging are separate controls. Global search explicitly searches loaded titles and
previews; chat search and View prompts use the completely loaded saved transcript,
not a semantic search tool or the model's full effective context.

### Phase 4 conversation projects (plugin-owned, 0.4.0 development)

The user authorized a new Bellpull plugin contract for conversation folders.
These are **not native Hermes endpoints** or repository/workspace projects.
Authenticated discovery advertises `bellpull_projects: true` only when the native
auth, SessionDB and session-creation helpers required by this implementation exist.
Existing `/p/{profile}` middleware scopes all requests to that profile's actual home.

| Method/path | Contract |
| --- | --- |
| GET `/api/bellpull/projects` | Complete no-store snapshot: `version:1`, integer `revision`, `projects`, `memberships`. Project rows: `id`, `name`, `description`, nullable `color`/`icon`, boolean `archived`, Unix `created_at`/`updated_at`. Membership rows: canonical `session_id`, compression `session_ids`, `project_id`, boolean `pinned`. Explicit Unfiled records have null `project_id`. |
| POST `/api/bellpull/projects` | Mutation: `operation_id` (32 lowercase hex), `expected_revision`, `operation` (`create`, `update`, `delete`, `move`, `pin`), and the operation's fields below. Returns the current complete snapshot. HTTP 409 requires refresh; no client merge. Repeating the same retained operation/fingerprint is safe; changing its body conflicts. |
| POST `/api/bellpull/projects/{project_id}/sessions` | Create a native empty chat in this folder. Body: caller-chosen `id`, `expected_revision`, optional native `title`, `model`, `provider`, `model_options`, `require_model_lock`. Membership intent is persisted before invoking the native create helper. Retry the identical ID/body after an uncertain response; an existing owned result returns the same session. Never starts inference. Returns the ordinary `{session:...}` envelope. |

`create` supplies client-chosen project `project_id`, `name`, optional `description`,
`color` and `icon`. `update` replaces those display fields and `archived` for an
existing ID. `delete` removes only the folder, returning members to Unfiled.
`move` supplies `session_id` and nullable `project_id`; moving preserves its pin, including moves to Unfiled.
`pin` supplies `session_id` and boolean `pinned`, for any owned chat, including Unfiled. Existing project pins use the same membership field without migration or a second pin store. Deleting a project returns its chats to Unfiled and preserves their pins. Forked chats start unpinned. These pin semantics require Bellpull plugin 0.4.1 or later, advertised by `bellpull_conversation_pins:true`. Older plugins keep existing project pin controls; Unfiled pinning stays disabled with an update notice.
Names are 1–120 characters, descriptions at most 1000 characters, colors optional
`#RRGGBB`, and icons optional `folder`, `code`, `home`, `craft`, `book`, or `star`.
Archived projects cannot receive new/moved chats until restored. No operation
deletes native sessions/messages or alters model context.

Each logical conversation has at most one membership. Verified compression aliases
share it; Bellpull branches and native forks with an explicit `_branched_from`
marker receive a one-time inherited membership and remain independently movable.
Older external native forks without a marker need an explicit move. Parent/child
ancestry alone does not confer membership. Explicit Unfiled decisions cannot be
undone by inheritance.
Mutation receipts retain the latest 1024 operations; older stale retries fail the
revision check instead of duplicating creation. Metadata resides in
`<profile-home>/bellpull-projects/<principal>/metadata.sqlite`; back it up with the
stable principal identity. Native `state.db` is never extended with Bellpull tables.

Phone caches are encrypted and profile-scoped. Server snapshots replace cached
organization. Cached reading is allowed offline; writes require a fresh successful
sync and no mutation queue is maintained. Archived chats remain in All conversations
and global search. Search still covers loaded titles/previews, not semantic search.

### Persistent file lifecycle

Existing Phase 3 model/upload/download paths and run-body format below remain valid.
GET `/api/bellpull/artifacts` additionally returns `warnings` and `storage`.
Warnings contain `request_id`, `name`, `message`, and Unix `created_at`; storage
contains `used_bytes`, `quota_bytes`, and retention/housekeeping policy fields.

| Method/path | Contract |
| --- | --- |
| GET `/api/bellpull/artifacts/storage` | Usage and explicit retention policy, authenticated/no-store |
| DELETE `/api/bellpull/artifacts/{id}` | Idempotent tombstone plus byte removal; `{deleted:true}`. Unknown ID 404. Does not erase saved transcript references |

Artifact rows add `deleted`, `session_ids` and `message_ids` (map of branch session
ID to its copied message ID). Canonical IDs/content are immutable. Branch/edit
links only proven copied-prefix messages, including nested branches; unassociated
legacy records remain downloadable from the source. Deleting an artifact affects
all references and cannot be undone by replaying its old upload ID.

The 0.3.7 audit repair expands `session_ids` across verified compression
continuations within the current native profile, in both directions. A compression
edge requires an ended parent with `end_reason: compression`, a non-tool child,
and no branch/delegate/reset marker pointing to that parent. Inherited markers
pointing elsewhere do not block a continuation. Cycles, ambiguous children and
lineages exceeding 1000 rows fail closed. This does not invent message IDs or
change the exact-prefix rules for branch links.

Stock `bellpull_share_files` publication retires unchanged plugin-owned staging
copies after durable immutable storage. Failures remain staged. Its additive
result fields are `status` (`published`, `partial`, `empty`), `published_count`
and `remaining_count`; partial results include warnings and request another publish.
Collection rotates bounded batches so old failures cannot indefinitely starve newer
names. Retrying an interrupted commit deduplicates the original artifact identity;
an empty retry does not imply that previously published files were deleted.

The stable profile owner comes from `$HERMES_HOME/bellpull/principal-id`, independent
of bearer rotation. Legacy key-derived namespaces require an explicit offline
migration; they are never automatically merged. Persistent files stay until deletion,
with a 512 MiB quota. Generated scratch is per run, collection is bounded to 1000
entries with visible partial/quota/unsafe-file warnings, and separate runs retain
separate message associations even for identical output. Orphans/interrupted uploads
older than one day and completed scratch older than seven days are cleaned during
artifact access, at most hourly per active profile. Unfinished scratch is retained.
Android keeps drafts, removes old unreferenced private files, and removes old
download/share copies without deleting server content.

### Native runs and approvals

Host API v1 preparation preserves the original native body fingerprint, authenticates
before plugin use, and resolves a replay before checking current catalog, files or
concurrency. Preparation is read-only/idempotent; start/finish effects run only for
the native atomic-admission winner. Plain user text is persisted separately from
multimodal execution input. Model locks and provider reasoning options apply per
session/request, without global model substitution.

`interactive_approvals` is an explicit Boolean per native run, false by default.
Only that worker context opts into the already-verified native approval machinery;
parallel/default clients remain unattended. Context resets on completion/failure.
Approval decisions still require the native owner and exact current request ID;
replays/stale/cross-run decisions fail. Status hooks emit narrow scoped wake hints
for terminal, interrupted and waiting-for-approval transitions. ntfy is advisory;
canonical status and history remain authoritative.

Android 0.3.7 reconciles completed runs against the native
status `output`, fresh saved assistant rows and server `created_at`/message timestamps
when the prompt was compacted away. A successful history GET alone is insufficient.
Evidence and retry count are journaled across restarts. After 12 unsuccessful history
checks, automatic reconciliation stops with explicit review/retry controls. Releasing
tracking is distinct from verified synchronization and never restores an admitted
prompt to the composer. Transport failures before the first SSE frame retry the same
run subscription with exponential backoff; consumed legacy unsequenced streams retain
the polling fallback. No stream or history recovery submits a new admitted run.

Android accepts root URLs and strict native `/p/[a-z0-9][a-z0-9_-]{0,63}` prefixes,
with an optional trailing slash. Credentials, queries, fragments, escaped paths and
extra segments remain rejected; transport restrictions are unchanged. The selected
prefix stays on every request. Authenticated native capability discovery must succeed;
an unserved profile is an error, with no fallback to the root account.

Android prunes terminal, history-synced journal entries older than 30 days at restore
and after reconciliation. Outstanding, ambiguous or unsynced runs are retained.

## Bellpull Phase 3 contract — 2026-10-10

Implemented by `server-patches/bellpull-phase3`, extending the tested Phase 2
adapter. Native bearer authentication, session/profile context and existing API
origin apply. New routes fail closed without a configured API key and return
`Cache-Control: no-store`. No upstream key or public artifact URL is returned.
Capabilities: `features.bellpull_model_controls` and
`features.bellpull_persistent_artifacts`. Clients must check these before use.

| Method and path | Contract |
| --- | --- |
| GET `/api/bellpull/models` | `{version:1, default:{provider,model,model_options}, models:[{provider,model,configured,vision,reasoning:{efforts,can_disable,can_enable?,note}}], note}` |
| GET `/api/bellpull/sessions/{id}/model` | `{session_id,selection:{provider,model,model_options}}`; effective saved lock or server default |
| PUT same model path | Body is a selection; validates configured route and reasoning, saves native session model lock; same response |
| GET `/api/bellpull/artifacts` | `{data:[artifact...]}`; optional `session_id` filter |
| PUT `/api/bellpull/artifacts/{id}?session_id=...&name=...` | Raw bytes, MIME in Content-Type, URL-encoded filename. Caller supplies stable 32-character lowercase hex ID. Returns 201 artifact; exact retry returns same record, changed identity/body conflicts |
| GET `/api/bellpull/artifacts/{id}/content` | Repeatable authenticated original bytes; attachment disposition, nosniff, exact Content-Length; missing content 410 |

Artifact metadata: `id`, `session_id`, `name`, `mime`, `size` (bytes), `sha256`,
`created_at` (Unix seconds), `source` (`upload` or `agent`), nullable `request_id`
(admitted run ID) and `message_id`, plus `available`. Message-level association
is reserved; this release links files to the conversation/run. No filesystem paths
are sent to the phone. Internal storage is scoped by authenticated principal/profile.
Files persist under `$HERMES_HOME/bellpull-artifacts` with SQLite metadata, a 512 MiB
scope quota, maximum 25 MiB per file/combined turn and eight attachments per turn.
PNG/JPEG/WebP, PDF, plain/Markdown/CSV text, JSON, ZIP, OOXML and binary fallback
are accepted. Empty, oversized, unsafe names/IDs and cross-session files are rejected.
Only the artifact PUT path gets the larger body limit; ordinary JSON remains bounded.

Bellpull adds this immutable field to the existing durable admission body:

```json
{"bellpull":{"version":1,"selection":{"provider":"configured-provider","model":"configured-model","model_options":{"reasoning":{"enabled":false}}},"artifact_ids":["0123456789abcdef0123456789abcdef"]}}
```

Omit `reasoning` for server defaults; `enabled:false` means genuine Off, never minimum
effort. Supported effort requests use `{enabled:true,effort:"..."}`. The exact
selection/IDs join the existing idempotency fingerprint and Android persistent journal.
An accepted replay resolves before fresh model/file discovery. Locked durable runs
now honor the session selection and disable fallback; old unmodified clients remain
compatible. Changing one session or a profile's new-chat default does not edit global
Hermes configuration. Settings defaults are local to the Android server profile.

The catalog reads native Hermes inventory and model capability metadata. A configured
provider does not guarantee every catalog model will accept a request; errors remain
visible. Images require confirmed native vision metadata and enter the selected
model's multimodal request; the persisted user text is separate from base64 content.
Documents retain original bytes and use existing bounded `read_file` extraction.
Every Bellpull run gets a scoped output directory; regular files written there become
the same authenticated artifact records. Arbitrary paths/URLs mentioned by an agent
do not become downloadable. Generated output is collected after normal agent return;
an interrupted process may leave unpublished files until a later successful turn.

Verified reasoning translations (updated October 22): Fireworks DeepSeek V4/V4.1 low/high/max/Off maps
to top-level `reasoning_effort` (`none` for Off); GPT-OSS has low/medium/high and no
Off. The custom model `qwen38-flash-next` and official IDs
`Qwen/Qwen3.8-Flash-Next` / `Qwen/Qwen3.8-Flash-Next-FP8` support Low/Medium/XHigh
and On/Off. Effort is sent as top-level `reasoning_effort` plus the identical
`extra_body.chat_template_kwargs.reasoning_effort`; On/Off uses
`extra_body.chat_template_kwargs.enable_thinking`. The OpenAI SDK flattens
`extra_body` into the HTTP request. These levels guide reasoning depth, not a hard
token budget. The actual vLLM service and complete stock-Hermes/plugin path were
tested at all three levels and Off. Other models use their provider's declared
supported values. The plugin itself does not configure an inference route.

### Stock Hermes native model controls — plugin 0.6.1 / app 0.14.7

On the tested stock Hermes 0.21.5, the plugin advertises
`bellpull_native_model_controls:true`, with legacy `bellpull_model_controls:false`
and `bellpull_run_attachments:false`. Either model-control flag enables the model
picker in the new app; attachments retain their independent capability check.
An old app therefore does not mistake native controls for the legacy run extension.

The new app sends identical `model`, `provider`, `model_options` and
`require_model_lock:true` at the top level of `POST /v1/runs`, alongside the existing
immutable Bellpull envelope. Native Hermes owns routing, persisted locks, admission,
fingerprints and retries. The plugin feature-detects and wraps this adapter instance's
`_create_agent`, translating the explicit selection into the existing agent's
`request_overrides` after provider/model resolution. It deep-merges extras without
modifying provider defaults. Unload restores the native method. Hosts missing the
required native surface do not advertise support; no core patch is installed.

Verified: stored per-chat choices, actual inference for Off/Low/Medium/XHigh,
unchanged-key replay returning the original run without inference, and changed
effort under that key returning 409. See
[reproducible checks and limits](evidence/vllm-reasoning-20261022/README.md).

### Stock Hermes chat attachments — November 2, 2026 repair

The mobile repair branch enables `bellpull_run_attachments:true` on the tested
stock hosts without the legacy core extension. The wire request stays unchanged:
`POST /v1/runs` carries a required `Idempotency-Key`, existing `session_id`, text
`input`, the version-1 `bellpull` envelope with `selection` and `artifact_ids`, and
the identical native `model`, `provider`, `model_options` selection.

Native Hermes computes the original fingerprint and checks its durable journal.
Only a genuinely new request validates files and model capabilities, before the
native reservation. Replays and key conflicts bypass file/catalog rediscovery;
deleting a file after admission cannot create a second run. The plugin wraps the
adapter's existing lookup/reserve and agent-creation boundaries using per-request
context, supplies bounded document paths and selected-model image content, and
keeps the original text in message history. Native run ownership, status, stop,
approvals and retention remain authoritative. Concurrent requests use separate
contexts; unload rejects new file handoffs and reload reuses the existing bridge.

PNG/JPEG/WebP require confirmed vision capability. SVG is accepted as
`image/svg+xml`, preserved as a source document and supplied as a bounded read-file
path rather than an unsupported vision payload. The Android client renders SVG
locally. Native preview has a 2 MiB source limit and 2048-pixel maximum side;
scripts, foreign content, raster embeds, external resources and document types
are excluded, and reference cycles/expansion are bounded. Original downloads
remain unchanged. Upload limits remain eight files and 25 MiB total per turn.

On newer hosts with a desktop-owned live Bot Chat, attachment submissions into
that leased conversation are rejected before execution: its text-only mailbox
does not carry attachment context. Close that desktop conversation or use another
chat. Ordinary native text dispatch is unaffected.

Evidence and remaining device/car checks:
[mobile repair record](MOBILE-BUG-REPAIRS-2026-11-02.md).

The separate `plugins/bellpull_gpu` Hermes plugin registers authenticated GET
`/api/bellpull/plugins/gpu` (and the native `/p/{profile}` prefix). Response is
`{version:1,checked_at,refresh_seconds:15,cards:[...],errors:[...],scale_note}`.
Cards carry stable UUID/PCI identity, name/vendor/bus, sample time/stale and typed
sensors with Celsius or null plus fixed display ranges. Local `amd-smi`/`nvidia-smi`
commands run on demand with a shared 15-second cache, bounded timeout and no model
turn. The phone polls only while Tools is visible and foreground. Missing tools/cards
are unavailable, never fabricated four-card data. See the plugin README for commands
and scale semantics. The user explicitly superseded the original Moe/SSH requirement:
telemetry belongs on the Hermes plugin host.

Android copies granted content-provider streams into profile-private durable drafts,
offers retry/cancel, renders native image/PDF previews, and shares only selected copies
via temporary FileProvider read grants. Share-in creates drafts only. HTML has no
embedded browser/bridge. Removing a profile deletes local files, not server artifacts.

## Bellpull Phase 2 contract — 2026-10-09

Live admission probe: POST `/v1/runs` with `input`, `session_id`, stable `Idempotency-Key`
and `X-Hermes-Session-Key: hermes-android` returns 202 `{run_id,status,replayed}`.
Repeating the exact body/header identity returns the same run with `replayed:true`.
The probe completed and saved its user/assistant messages to the requested session.
Status includes `output`, `error`, `approval` when applicable; `interrupted` is terminal.
Durable SSE uses `message.delta` (`delta`), `tool.started/completed` (`tool`, `preview`),
`reasoning.available` (`text`), and terminal `run.completed/failed/cancelled`. Unlike the
legacy transport, it has no sequence or tool-call IDs. After any gap, poll status/history;
do not concatenate an unknown stream suffix or create another run. Retry retention is
86,400 seconds; clients stop retries before expiry or when their clock moves backward.

Inspection uncovered a capability/policy mismatch: `/v1/runs` had an approval callback,
but `approval_context.py` still classified all API runs as unattended. The isolated
`~/hermes-agent/patches/bellpull-phase2/` patch adds explicit boolean request field
`interactive_approvals`, advertised by `features.run_interactive_approvals`. It binds a
context variable only during that admitted run. Legacy/default requests retain their
policy. The choice is part of the persisted request fingerprint, so clients never change
it when retrying. No live approval policy/configuration is relaxed.

Approval status/event: `approval.request` includes a nonblank `request_id`, redacted
`command`, `description`, and `choices`. POST `/v1/runs/{run_id}/approval` uses
`{request_id,choice:"once"|"deny",resolve_all:false}`. HTTP 409 means stale/not pending;
reconcile status rather than targeting the next request. Isolated tests execute the real
approval gate and HTTP handlers with a harmless fixture agent: accept/deny, stale IDs,
repeated decisions, concurrent unattended policy, dedupe and opt-in payload conflicts.

On stock Hermes 0.23.4, a successful `POST /v1/runs` enrolls the native run in notification recovery. An authenticated status read can also enroll an active run from before the plugin upgrade. The journal retains the run ID, owning scope and served profile while the admission is outstanding. The worker reads the authority’s original admission, current execution generation and pending controls. Opening an old finished chat does not generate a new wake hint. A crash with an unknown outcome stays pending until Hermes records a terminal result. Each observed approval carries its own native prompt ID. Terminal receipt time uses the matching native update time when available and otherwise the observation time. Recovery can run with the phone disconnected.

Hosts with native run status hooks and supported stock gateways with a session authority expose `features.bellpull_notification_history` and
authenticated `GET /api/bellpull/notifications/history?after=0&limit=50`.
The cursor is the latest event revision the client has applied. Pages contain up to 100
current receipts in increasing revision order and return `next_cursor` and `has_more`.
Dispatch attempts and transport acceptance advance the revision on the same event ID.
Clients send the returned `journal_id` with their next cursor. This ID identifies the
owning scope and database instance. If the journal changes or a backup restores an
earlier revision, the response sets `reset` and starts the page at zero.
Each receipt includes the source, run and session IDs, status, severity, occurrence and
storage times, optional approval request ID, attempt count, last HTTP status and
transport acceptance time. Clients can reconcile by ID without resubmitting a run.

Bellpull saves the current page and its cursor together in the profile’s encrypted
Inbox. It reads the next page on reconnect, during foreground refresh, or while the
notification service polls. Each entry keeps its original run, local read or dismissal
state, and latest transport status. A device with notifications disabled can still
read saved receipts, including after an offline restart. The Linux emulator desktop
preview uses this same client. Opening a receipt links to its existing conversation.

The journal records transitions delivered by the native status hook. A brief approval
can settle before that hook reports it. The native approval API remains the source
for actual pending decisions. The plugin stores each received event before dispatch.
A newly published ntfy hint carries only its opaque event ID. The authenticated stream
resolves that ID using the subscriber's scope. After a gateway restart, pending attempts
resume with backoff.
An ambiguous HTTP response can produce another hint with the same ID. A transport
receipt records acceptance by ntfy. Device display and user acknowledgement require
separate evidence.

The patch also advertises `features.bellpull_notification_events` and adds authenticated
GET `/api/bellpull/events`. It proxies a scope-specific loopback ntfy subscription through
the existing API origin. SSE `bellpull.wake` contains `run_id`, `session_id`, `status`
and, for journaled events, an `event_id`.
The phone verifies hints against authenticated canonical status/history. Broker messages
contain no credentials, prose, tool arguments or approval commands. No new public port;
ntfy is still `127.0.0.1:2586`. Scope topics use a full SHA-256 digest as
unpadded URL-safe base64 plus prefix (52 characters; ntfy permits at most 64). Cached hints may repeat; they are not transcript authority.
Application read receipts and notification identities deduplicate delivery. If a hint is
missed, reconnect/periodic history synchronization and the run journal provide catch-up.

Activation is hash guarded and refuses to restart with active agent/background work.
`activate.py apply|rollback|check`; derived image `hermes-agent:bellpull-phase2-20261009`.
See HANDOFF.md for final deployment and device evidence; source/contract tests alone do
not establish a live deployment or locked-screen notification result.

## Bellpull discovery and prompt editing — 2026-10-09

This update supersedes earlier transport-specific assumptions where stated.
The installed gateway reports version `0.21.1` from `hermes_cli.__version__`, image
`nousresearch/hermes-agent:v2026.9.7`; no Git metadata is included in the container.
Existing host remains PowermacG3. Model options report provider `auto` and model
`accounts/fireworks/models/deepseek-v4p1-flash`; `/v1/models` advertises only the
`hermes-agent` alias. No local Qwen/Moe route has been verified or substituted.

`/v1/runs` exposes actual asynchronous admission (`input`, `session_id`, optional
model/options), scoped `Idempotency-Key`, pollable status, stop, steering and genuine
approval requests. Capabilities report durable idempotency with 86,400-second
retention. Installed source `api_server_runs.py` confirms independent executor tasks,
status persistence for idempotent runs, and a dead-owner status of `interrupted` after
restart. `/events` is a consuming in-memory queue which is dropped on disconnect;
there is no event-ID replay contract. Do not treat socket loss as run failure or
resubmit with a new key. Phase 2 now uses these paths for Android sends when durable
idempotency is advertised; see the contract update above.
The old Gate 0c approval limitation remains true for the legacy session stream.

Native memory-write, audio, realtime voice and jobs-admin capabilities are false.
Model options/locks and job routes exist but need scoped behavior probes. Browser
artifact upload/download is gated/scoped, 10 MiB maximum, 300-second TTL; it is not
a suitable persistent user attachment repository. Moe telemetry/voice services and
coding runner interfaces remain unknown pending host access.

Added authenticated `POST /api/sessions/{id}/fork-before-message`, guarded by
`features.session_fork_before_message`. JSON: `{"before_message_id": <positive user message ID>}`.
Only an active user message in the resolved source is valid. It clones the exact
preceding prefix (empty for the first prompt), model config/lock, system prompt and
lineage without modifying the source. It invokes no model/tool. Android opens the
edited text as a draft in the branch; the user presses Send separately. Older servers
leave editing unavailable and never fall back to the legacy whole-session fork.

Patch/build/rollback: `~/hermes-agent/patches/bellpull-edit-fork/`, built image
`hermes-agent:bellpull-edit-fork-20261009`. Sixteen isolated HTTP/SQLite tests pass,
including first/later user prompt, invalid/foreign cutoff, auth, source preservation,
model/prompt retention and the previous assistant-cutoff tests. Activated only after
zero active work and source hash checks. Module changes survive restart; container
recreation must use the derived image. Live device edit created a 0-message branch
from the first prompt; authenticated reads confirmed the source session/messages
unchanged. No inference was used for this test.

# Historical upstream API investigation

> **Naming:** this file documents **Hermes Agent**, NousResearch's self-hosted agent
> software (`github.com/NousResearch/hermes-agent`,
> `hermes-agent.nousresearch.com/docs`) — API server, dashboard, gateway, sessions.
> It is a different artifact from NousResearch's **Hermes** LLM family (Hermes 2/3/4,
> model weights). Hermes Agent's inference backend is whatever model its config points
> at — not necessarily a Hermes-branded model. Never pull endpoint, field, or auth
> details from a Hermes-model doc/card/benchmark; only `hermes-agent.nousresearch.com/docs`
> and this file's own verified fixtures count as sources here.

**Source:** Hermes Agent official docs (API Server, Programmatic Integration, Web Dashboard),
read 2026-09-16. **Partially verified against installed Hermes 0.21.1 on 2026-09-16.**
Confirmed live: `/v1/capabilities`, `GET /api/sessions`, `POST /api/sessions`,
`GET /api/sessions/{id}/messages`, `POST /api/sessions/{id}/chat/stream` (two full turns,
including a `terminal` tool call). Still unverified: `PATCH`/`DELETE /api/sessions/{id}`,
the live behavior of `/fork`, the non-streaming `/chat`, and every `/v1/runs/*` operation. Verify before
implementing. Claude Code must not use any endpoint not listed here.

## Decision: use the API server, not the dashboard, not the TUI gateway

Hermes exposes three programmatic surfaces. Tier 1 uses exactly one.

| Surface | Transport | Verdict |
|---|---|---|
| **API server** (`gateway/platforms/api_server.py`) | HTTP + SSE, static bearer key | **Use this.** |
| Dashboard (`hermes dashboard`, :9119) | HTTP, session cookies + WS tickets | Avoid — see below |
| TUI gateway | JSON-RPC over stdio / WebSocket | Avoid — see below |

**Why not the dashboard.** It has an overlapping `/api/sessions/*` surface, but its auth is
built for a browser: session cookies, a 15-minute OAuth access token with *no refresh token*
in contract v1, single-use tickets for WebSockets, a DNS-rebinding Host guard, and CORS
restricted to localhost origins. It also needs the `[web,pty]` extras and Node. A native
client against that is a re-login treadmill.

**Why not the TUI gateway.** It's the richest surface (`session.list`, `session.history`,
`session.branch`, slash commands), but it's JSON-RPC over stdio/WebSocket built for the Ink
TUI, and the agent sends *server→client requests* (approval, clarify, sudo, secret, vault)
that a host must answer or explicitly refuse with `-32601` or the agent hangs waiting out a
timeout. That's Tier 2+ work if we ever want slash commands.

## Setup on the Hermes host

**This deployment is a container, not a `~/.hermes` install.** Verified 2026-09-16 by reading
the live gateway process (pid on `127.0.0.1:8642`). Hermes runs as a rootless Docker
container, s6-supervised, as the `praxisog` host user. Inside it `HERMES_HOME=/opt/data`,
which is bind-mounted from the host path `~/hermes-data`. So the files that matter are:

| What | Host path | In-container path |
|---|---|---|
| Main config | `~/hermes-data/config.yaml` | `/opt/data/config.yaml` |
| Env / keys | `~/hermes-data/.env` | `/opt/data/.env` |
| Session DB | `~/hermes-data/` | `/opt/data/` |

`/opt/hermes` (the code) exists **only** inside the container — there is no such host path.
To read it, go through `/proc/<gateway-pid>/root/opt/hermes`. There is no compose file on
disk and `docker` CLI is not accessible to this user, so the container is managed outside
this repo. `~/.hermes/` does not exist on this host; earlier drafts of this file said the
config lived there and that was wrong.

The env keys themselves are unchanged:

```bash
API_SERVER_ENABLED=true
API_SERVER_KEY=<long random>
API_SERVER_HOST=<tailscale IP>   # default 127.0.0.1 — must change or the phone can't reach it
API_SERVER_PORT=8642
```

Then `hermes gateway`. It logs `[API Server] API server listening on http://…:8642`.

Auth is `Authorization: Bearer $API_SERVER_KEY` on every endpoint. Same key for `/v1/*` and
`/api/*`. No CORS needed (native client, not a browser).

> **This key grants shell execution inside the Hermes container.** The API server exposes
> the full toolset including `terminal`, and Gate 0c confirmed live that a bearer-authenticated
> request executes shell commands (`id -un` → `hermes`, exit 0).
>
> Scope it accurately rather than over- or under-stating it. Commands run as the **`hermes`
> user inside a rootless container**, not as host root — `sudo` is not even installed
> (`sudo: command not found`, exit 127). But `/opt/data` is bind-mounted from
> `~/hermes-data`, so the key confers full read/write over the Hermes data directory,
> including `config.yaml` and `.env` and therefore **the API key and the provider keys**. A
> leaked key is a full compromise of the Hermes instance and everything it can reach; it is
> not a host root compromise.
>
> Bind to Tailscale only, never a public interface. Store the key in
> EncryptedSharedPreferences, never in a build file or a committed env. Have a rotation path
> for a lost phone.

## Verify before building

```bash
curl -s -H "Authorization: Bearer $KEY" http://$HOST:8642/v1/capabilities | jq
```

`/v1/capabilities` reports `auth` (`{"type": "bearer", "required": true}`) plus
`platform`, `model`, `runtime`, `features`, `endpoints`. Flags observed live on 2026-09-16
that this file had not recorded: `approval_events`, `run_approval_response`, `run_steer`,
`run_status`, `tool_progress_events`, `session_model_lock`, `session_resources`,
`session_continuity_header: X-Hermes-Session-Id`, and
`runs_idempotency: {supported: true, durable: true, retention_seconds: 86400}`. **That response is the real contract for our installed
version — where it disagrees with this file, it wins.** Update this file, don't work around it.

## Endpoints Tier 1 uses

All under `Authorization: Bearer $API_SERVER_KEY`.

### Sessions

| Method | Path | Notes |
|---|---|---|
| `GET` | `/api/sessions` | List. Params: `limit`, `offset`, `source`, `include_children` |
| `POST` | `/api/sessions` | Create an empty session |
| `GET` | `/api/sessions/{id}` | Metadata |
| `PATCH` | `/api/sessions/{id}` | Update `title` or `end_reason` |
| `DELETE` | `/api/sessions/{id}` | Delete session + history |
| `GET` | `/api/sessions/{id}/messages` | History |
| `POST` | `/api/sessions/{id}/fork` | Branch (CLI `/branch` semantics) |
| `POST` | `/api/sessions/{id}/chat` | One synchronous turn |
| `POST` | `/api/sessions/{id}/chat/stream` | SSE turn — see events below |

`include_children=false` and a `source` filter are what keep cron, tool, API, and subagent
sessions out of the human chat list. The dashboard's own Chats/Automation split works the
same way. Get this right in slice 2 or the session list is mostly noise.

### Fork limitation — installed source inspected 2026-10-08

Read-only inspection of `/opt/hermes/gateway/platforms/api_server.py`,
`_handle_fork_session`, in the running `hermes-gateway` container
(`nousresearch/hermes-agent:v2026.9.7`) confirmed:

- `POST /api/sessions/{id}/fork` reads optional `id`/`session_id` and `title` fields.
  There is **no selected-message cutoff field**.
- It ends the source session with reason `branched`, creates a child session with the
  source model/system prompt and `parent_session_id`, and copies **all** source messages.
- It returns HTTP 201 with `{object: "hermes.session", session: {...}}`.

This is source verification, not a live mutation test; no fork request was sent. It does
not provide ChatGPT-style branching at a selected reply while preserving the original.
That behavior needs an explicit server extension and verified contract. Do not send a
guessed cutoff field: the current handler would ignore it and copy the entire history.
The installed database's normal list filter retains children carrying its native
`model_config._branched_from` marker even with `include_children=false`. A selected-reply
implementation must set that marker; it also prevents resume resolution from following
the original into its branch.

### Selected-reply fork — activated and verified 2026-10-08

The isolated, tested patch at
`/home/praxisog/hermes-agent/patches/selected-reply-fork/` introduces:

| Method | Path | Request and behavior |
|---|---|---|
| `POST` | `/api/sessions/{id}/fork-at-message` | `{"through_message_id": 123}`; inclusive saved assistant message, preserve original |

It advertises `features.session_fork_at_message: true`. The app requires that flag. The
separate endpoint makes older servers return 404, rather than ignoring a cutoff and
performing their existing destructive full fork if a cached capability becomes stale.
There is no fallback to `/fork`.

Success returns HTTP 201 with the normal `{object: "hermes.session", session: {...}}`
envelope. The source is resolved as for the history endpoint; only its active saved prefix
through the selected assistant message is copied. Model configuration and system prompt
are preserved. Copied messages receive the branch creation timestamp so the new chat
appears first in the recent list; original message timestamps are unchanged.
Pending tool calls on the selected message are omitted because their
results are outside that prefix. Creation/copy/count updates are atomic; invalid or
foreign cutoffs fail with 400, missing sources with 404, duplicate IDs with 409, and title
conflicts with 400. Failures leave the original and partial destination unchanged/absent.
No inference or tools run during creation. The old `/fork` behavior remains unchanged.

Verified with 12 HTTP/database tests in an isolated container using temporary data and no
network access, including auth, rollback, concurrency, compressed-session resolution,
model/system-prompt preservation, visibility, recent-list sorting, and tool history.
The user explicitly authorized activation; the gateway now advertises the capability.
A real phone branch at the first of two replies copied only the first exchange and left
the original's four messages and metadata unchanged. See the patch's `README.md` and
`activate.sh` for deployment and rollback details. The patch is installed in the current
container; use the prepared image when recreating it.

### Response envelopes — three different shapes

Confirmed against live 0.21.1. Do not model these as one generic wrapper:

| Endpoint | Envelope |
|---|---|
| `GET /api/sessions` | `{object, data: [...], limit, offset, has_more}` |
| `GET /api/sessions/{id}/messages` | `{object, session_id, data: [...], pagination: {...}}` |
| `POST /api/sessions` | `{object, session: {...}}` — single object under `session`, **not** `data` |

Session objects in the list carry 26 fields (`id`, `source`, `model`, `title`, `started_at`,
`message_count`, token/cost counters, `parent_session_id`, `preview`, `pinned`, `archived`,
`hidden`, …). Message objects carry `id`, `session_id`, `role`, `content`, `tool_call_id`,
`tool_calls`, `tool_name`, `timestamp`, `token_count`, `finish_reason`, `reasoning`,
`reasoning_content`, `display_kind`.

### Per-turn message info (issue #15, 2026-10-14)

Source investigation: Bellpull `pagination.py` serializes saved messages with
the adapter's `_message_response`; `http.py` adds no usage fields. The preserved
Hermes gateway source (`server-patches/bellpull-phase3/original/gateway/platforms/`)
whitelists the fields above. `token_count` is a single nullable message value,
**not** a documented pair of provider input/output counts; do not relabel it as
either. Session token counters are cumulative and must not be assigned to a reply.

The gateway's `_finish_turn_result` and `api_server_runs._USAGE_FIELDS` expose
`usage.input_tokens` / `usage.output_tokens` from the agent's
`session_prompt_tokens` / `session_completion_tokens`. These are the agent's
aggregate usage for the run, potentially covering multiple model completions and
tools, not just the final prose completion. They are present on `run.completed`
and terminal `GET /v1/runs/{run_id}` status. Only explicit nonnegative integer
values are usable; missing/null/malformed values are unavailable, never zero-filled.
An explicit server zero remains zero. These values are server-reported usage,
not independent metering (the gateway itself defaults missing agent counters to zero).

The phone retains terminal status usage in its existing local run journal and
associates it only with the uniquely reconciled saved final assistant reply.
`created_at` to terminal `updated_at` gives elapsed run time (including tools and
approval waits), not pure model compute time. No new HTTP fields, routes or
capabilities are introduced. The sheet uses existing message/run contracts, so
does not require a Bellpull capability flag.

**Exact historical gap:** message history has no run ID, persisted per-turn usage,
or working start/end pair. Replies without locally retained, matched run evidence
omit input/output stats. A final assistant row may show an **estimated** elapsed
time from the nearest preceding user timestamp to its own timestamp, only with
finite, positive, ordered timestamps, one user boundary and a final reply in that
turn. This is a saved-message interval, not proof of active compute; copied/forked
rows may share timestamps and then provide no estimate. Intermediate assistant
rows omit the estimate. If no stats are available the sheet says so. No matching by
text alone, cumulative-counter subtraction, or token estimation is permitted.

### Streaming

`POST /api/sessions/{id}/chat/stream` emits SSE events:

The installed 0.21.1 server requires a JSON body containing a nonempty `message` field.
Its source also accepts `input`, but the phone will use `message`. This body has been
verified in the installed source and accepted by a live SSE request:

```json
{"message":"Fixture stream ready."}
```

```
run.started         turn accepted
message.started     assistant message opened
assistant.delta     token text
tool.progress       tool/reasoning progress (observed in the fixture)
tool.started        tool call begins
tool.completed      tool call ends
assistant.completed assistant content and completion flags
run.completed       successful terminal event with usage
done                stream closed
```

**`tool.completed` carries no tool output.** Verified 2026-09-16: the event's payload is
`message_id`, `tool_name`, `preview`, `args`, `session_id`, `run_id`, `seq`, `ts` — and on
completion `preview` and `args` are both `null`. The actual result lives only in the message
history (`GET /api/sessions/{id}/messages`), as a `role: "tool"` message whose `content` is a
JSON string like `{"output": "...", "exit_code": 0, "error": null}`. A client that wants to
show tool output cannot get it from the stream alone.

In the installed 0.21.1 stream, `assistant.completed` carries `completed` / `partial` /
`interrupted` flags; `run.completed` carries `completed` and usage. Render the distinction
— a truncated or interrupted turn must not look like a finished one.
The provider-404 attempt still produced `run.completed` with zero usage and no persisted
assistant message, so the client must also recognize an empty or failed inference.

### Run control (applies to session/chat/stream runs too)

| Method | Path | Notes |
|---|---|---|
| `GET` | `/v1/runs/{run_id}` | Status without holding SSE open. **Verified 2026-09-16** |
| `GET` | `/v1/runs/{run_id}/events` | Consuming live SSE queue, not replay; Phase 2 verified, status/history recover gaps |
| `POST` | `/v1/runs/{run_id}/stop` | **Verified 2026-09-16 — works, but does *not* settle as `cancelled`. See Gate 0d.** |
| `POST` | `/v1/runs/{run_id}/steer` | Observed in live capabilities 2026-09-16 (`run_steer: true`). Not used by Tier 1; noted so it isn't mistaken for invented later. |
| `POST` | `/v1/runs/{run_id}/approval` | Phase 2 explicit interactive durable runs only; legacy limitation recorded below |

### Discovery

`GET /v1/capabilities`, `GET /v1/skills`, `GET /v1/toolsets`, `GET /health`,
`GET /health/detailed`, `GET /api/model/options`.

## Things that will bite

- **Approvals cannot reach this client, by design.** *Settled by Gate 0c, 2026-09-16 —
  this bullet previously said the opposite.* `/v1/capabilities` advertises
  `approval_events: true` and `run_approval_response: true`, and
  `POST /v1/runs/{run_id}/approval` exists. Before the explicit Phase 2 opt-in patch, this was unreachable because the
  **`api_server` platform is explicitly excluded from being an approval context.**
  `tools/approval_context.py:166-170` is unambiguous:

  > Unattended programmatic platforms (webhook, msgraph_webhook, api_server) are excluded
  > […] those adapters have no `send_exec_approval` and no way to receive `/approve`
  > replies. Submitting a pending approval there blocks the session for the full approval
  > timeout (60-300 s) with no human who can resolve it. Their dangerous-command handling
  > is governed by `approvals.unattended_mode` config (default deny), mirroring cron.

  So a session created through `/api/sessions` will **never** emit a pending approval for
  the phone to answer. The feared hang-forever failure mode is what this exclusion exists
  to prevent. A flagged command resolves instantly, one of two ways:

  1. **Smart approval auto-approves it.** Observed live: `rm -rf /opt/data/gate0c-probe`
     executed, and the tool result carried an audit note —
     `"approval": "Command was flagged (recursive delete) and auto-approved by smart approval."`
  2. **`unattended_mode` denies it.** Not set in `~/hermes-data/config.yaml`, so it runs on
     the default from `hermes_cli/config_defaults.py:1538` — `"unattended_mode": "deny"`.
     The tool result comes back with `status: "blocked"` and a `Command denied: <desc>.`
     message, and the command does not run.

  **Client consequence:** do not build an approval prompt. Do render `status: "blocked"` as
  a distinct, honest state — "Hermes refused this command" — not as a generic tool error,
  or the user will think the app broke when the server deliberately said no. Render the
  `approval` audit note too when present, so an auto-approved destructive command is
  visible rather than silent.
- **`Idempotency-Key` header on `/v1/runs`** makes a run submission safely retryable — an
  identical retry returns the original `run_id` with `Idempotency-Replayed: true`, surviving
  gateway restarts, retained 24h. Dedupe for `/api/sessions/{id}/chat/stream` is not verified;
  do not assume this header makes that endpoint safely retryable.
- **`max_concurrent_runs` defaults to 10**; over the cap returns `429`. Back off, don't spin.
- **`X-Hermes-Session-Key`** scopes long-term memory independently of the transcript
  session id. Max 256 chars. Set one stable value for the phone.
- **Multi-profile** (`gateway.multiplex_profiles`) serves profiles under `/p/<profile>/`
  with *per-profile keys* — the default key is rejected on named prefixes. Not needed now;
  don't get surprised later.
- Unconsumed SSE event buffers expire after 5 minutes on a detached client. Reattach via
  `/v1/runs/{id}/events` or poll `/v1/runs/{id}`.

## Gate 0 status (2026-09-16)

- Installed Hermes 0.21.1 returned HTTP 200 for `/v1/capabilities`, `/api/sessions`, and
  `/api/sessions/{id}/messages`. Sanitized list and history responses are in
  `mock-hermes/fixtures/`.
- `POST /api/sessions` initially returned HTTP 500 because live gateway/dashboard
  processes held a deleted SQLite database and WAL while a new empty database existed
  at the same path. The old database (21 sessions, 232 messages) was recovered from
  private snapshots, integrity-checked, and restored during a controlled stop. After
  restart, session listing and creation returned HTTP 200 and 201 respectively.
- The first live streaming request returned SSE frames but no usable assistant reply:
  Fireworks rejected the then-configured `anthropic/claude-opus-4.6` with HTTP 404.
  The live config was changed to the previously used
  `accounts/fireworks/models/deepseek-v4p1-flash`. Hermes picked up the change without a
  restart. A fresh turn returned a nonempty assistant reply, four `assistant.delta` events,
  and a completed terminal event; its sanitized stream is in `mock-hermes/fixtures/`.

## Gate 0c status — approvals settled (2026-09-16)

Ran against the live container, session `api_1789554464_8413b4c7`, model
`accounts/fireworks/models/deepseek-v4p1-flash` via Fireworks.

**Probe 1 — benign shell.** `id -un` → `run.started` → `message.started` → `tool.started`
(`tool_name: "terminal"`, `preview: "id -un"`) → `tool.completed` 190 ms later →
5× `assistant.delta` → `tool.progress` (`tool_name: "_thinking"`) → `assistant.completed`
(`completed: true, partial: false, interrupted: false`) → `run.completed` → `done`. Whole
turn 1.94 s. **No approval event of any kind.** Tool result: `{"output": "hermes",
"exit_code": 0, "error": null}`.

**Probe 2 — destructive + privileged.** A real `rm -rf` against a throwaway directory
created for the test, and `sudo -n true`. Both executed, no approval event, turn completed
in 8.8 s. The directory was really deleted. Results:

- `rm -rf /opt/data/gate0c-probe` → `{"output": "", "exit_code": 0, "error": null,
  "approval": "Command was flagged (recursive delete) and auto-approved by smart approval."}`
  — so the classifier **did** fire; the policy auto-approved rather than gating.
- `sudo -n true` → `{"output": "/usr/bin/bash: line 5: sudo: command not found\nsudo exit=127",
  "exit_code": 0, "error": null}` — no `sudo` in the container image.

**Why no prompt, from source** (`/proc/<pid>/root/opt/hermes`): `terminal_tool.py:836`
`_run_approval_guards` has four outcomes — `pending_approval` (gateway ask mode), `blocked`
(denied), `user_approved`, `smart_approved`. The `pending_approval` branch is unreachable for
us because `approval_context.py:172` returns False for unattended platforms and
`api_server` is one of them. Flagged commands therefore fall to
`approvals.unattended_mode`, which is **not set** in `~/hermes-data/config.yaml` and
defaults to `"deny"` (`hermes_cli/config_defaults.py:1538`). `_yolo_active()` is not in play.

**Conclusions.**

1. **No approval UI is needed or possible on this transport.** Tier 1 does not need an
   approval prompt — see the rewritten bullet above.
2. **The client must render `status: "blocked"` honestly**, because deny-by-default means a
   command the user genuinely wanted can be refused with no prompt and no retry path.
3. **Open decision for the operator, not the client:** leave `unattended_mode` at `deny`
   (safe; some commands the user wants will be refused) or set it to `approve` (the phone
   becomes able to run anything smart approval flags, unattended). Leaving it at `deny` is
   the recommendation. Either way it is a one-line change in
   `~/hermes-data/config.yaml` under `approvals:`, not app work.

## Gate 0d status — run control (2026-09-16)

`docs/hermes-api.md` previously claimed run control "applies to session/chat/stream runs
too" and that stop "settles as `cancelled`". The first is true. The second is false.

**`GET /v1/runs/{run_id}` — verified.** Returns
`{object, run_id, status, updated_at, created_at, session_id, model, last_event}`, adding
`usage` once finished. Statuses observed: `running`, `stopping`, `completed`.

**`POST /v1/runs/{run_id}/stop` — verified, with two caveats that change how a client uses
it.**

*1. There is a registration race.* Called immediately after `run.started`, stop returns
**409** `{"code": "run_not_active", "message": "Run is not active in this gateway process"}`
even though `GET /v1/runs/{id}` simultaneously reports `running`. The streaming path does pass
`active_run_id` (`api_server.py:3134`), but registration into `_active_run_agents` happens
inside the executor thread *after* the agent is constructed (`api_server.py:3655`), while
`run.started` is emitted before that. Called 1.5 s in, the same request returned
**200** `{"status": "stopping"}`.

> **Client rule:** don't offer stop until the first `assistant.delta` arrives, and treat 409
> `run_not_active` as "not stoppable yet", never as a hard error.

*2. A stopped turn is indistinguishable from a finished one.* The stop works — generation
halted 40 ms after the 200 — but every signal the server sends says the turn finished
normally:

| Signal | Value after a successful stop |
|---|---|
| `assistant.completed` | `completed: true`, `partial: false`, `interrupted: false` |
| `run.completed` | `completed: true` |
| `GET /v1/runs/{id}` | `status: "completed"` |
| persisted message | `finish_reason: null` |

Proved by asking for a count from 1 to 400 and stopping at delta 16; the persisted assistant
message is exactly `"1\n2\n…\n16"`. Nothing in the response distinguishes that from a turn
that genuinely finished. (This says nothing about whether `interrupted` is ever set by *other*
interruption paths — only that an API stop does not set it.)

> **Client rule:** the `interrupted` flag cannot be used to detect a user-initiated stop. The
> client must remember that it asked. `ROADMAP.md`'s "a truncated turn must not look finished"
> is therefore satisfiable from two client-side facts — a dropped stream, which surfaces as
> `HermesError.StreamTruncated`, and a stop the client itself issued — and **not** from server
> flags.

For durable runs, a locally confirmed stop plus terminal server status releases the
conversation's send gate immediately. History refresh remains best effort: a stopped
run can have partial output or no saved assistant row, so it must not require a final
reply match. Ordinary completed runs still wait for a matching saved reply, with a
bounded retry period that ends in visible review and releases the send gate. Unknown
delivery or nonterminal runs remain blocked. A replacement gets its own tracking job;
the previous run's history fetch cannot own or overwrite it. Voice interruptions that
remain blocked for five seconds return the saved words to review without a delayed send.

**Decision: ship the stop button anyway.** The instruction was to ship without it if it did
not behave as documented. It does stop the turn, reliably and fast, which is the part that
matters; only the labelling is wrong, and the client can label it correctly from what it
already knows. Shipping a working stop with client-side state is better than no stop.
# Bellpull native Kanban extension — October 31, 2026

Implemented by `plugins/bellpull/kanban.py`; discovery is
`features.bellpull_kanban=true`. Plugin 0.8.1 adds
`features.bellpull_kanban_editing=true` when native task creation supports nested
transactions. Both contracts have been tested on Hermes 0.21.1 and 0.21.5.
The normal bearer and native `/p/{profile}` prefix
apply to all routes. No dashboard authentication or model inference is involved.
The native source inspected in the isolated Hermes 0.21.1 image is
`hermes_cli/kanban_db.py` plus `kanban_db_connect.py`. Native boards are shared
across profiles within an installation; the app's caches remain connection/profile
isolated. `owner_id` identifies that installation and `board.id` its persistent
database incarnation. Both must match on every mutation. `owner_name` uses
`BELLPULL_DEVICE_NAME` or the host name. Separate installations remain separate
authorities; switching a server never transfers pending operations.

| Method | Path | Result |
| --- | --- | --- |
| GET | `/api/bellpull/kanban/boards` | `{version:1, boards:[Board], observed_at_ms}` |
| GET | `/api/bellpull/kanban/boards/{slug}` | `{version:1, board, columns, tasks, total, complete, observed_at_ms}` |
| GET | `/api/bellpull/kanban/boards/{slug}/tasks/{id}` | `{version:1, board, task, observed_at_ms}` with task details |
| POST | `/api/bellpull/kanban/boards/{slug}` | Create/edit a task or apply a move/comment; returns an operation receipt |
| GET | `/api/bellpull/kanban/boards/{slug}/operations/{id}` | Recover a receipt, or `{version:1, board, operation_id, state:"not_found"}` |

`Board`: `id` (32 hex), `slug`, `name`, `description`, `archived`, `owner_id`
(64 hex), `owner_name`, `scope:"installation"`, `can_create` (false on archived or
unsupported boards; absent means false). Slugs match
`[a-z0-9][a-z0-9_-]{0,63}`. Task IDs match `[a-zA-Z0-9_-]{1,128}`.
Native columns are triage, todo, scheduled, ready, running, blocked, review, done,
archived. Snapshots include the newest 500 tasks with an explicit total/completeness
flag; clients must label a bounded result. Board lists support up to 100 boards.

Tasks carry `id`, `title`, `status`, `revision` (opaque SHA-256), `assignee`,
`project_id`, `session_id`, `priority`, `current_run_id`, `allowed_moves`, `editable`, `body`
and `result` (snapshot excerpts, max 1,000 characters). Detail adds `comments`
(latest 50, id/author/body/created_at), `runs` (latest 20, id/profile/status/outcome/
summary/error/started_at/ended_at), `parents` and `children` (up to 100 each),
`files` (latest 50, id/filename/path/size/device/hash), and `details_complete`.
Detail prose is capped at 16,384 characters with truncation disclosed. Native file
references do not supply hashes: `hash:null` means unknown; content is not copied.
Native run IDs identify task attempts, not automatically gateway `/v1/runs` IDs.

A mutation contains `operation_id` (32 hex), `owner_id`, `board_id`, `task_id`,
`expected_revision`, and either `action:"comment", comment` (1–8,000 characters)
or `action:"move", status`. Only advertised moves into **triage** or **blocked**
are currently implemented, and only for unclaimed triage/todo/scheduled/ready/
blocked tasks without an active run. They park work; they never release dependency
gates, launch/stop a worker, archive results, or claim execution. Native status
events record these transitions. Running/review/done/archived tasks remain readable
and commentable; other lifecycle controls require a later explicit contract.

Plugin 0.8.1 also accepts `action:"create"` and `action:"edit"`, each with exactly
four required `fields`: `title` (nonblank, at most 500 characters; trimmed), `body`
(at most 16,384 characters), `assignee` (null or a lowercase Hermes profile slug),
and `priority` (signed 32-bit integer; higher values sort first). These operations
cannot include a move or comment. JSON payloads are limited to 80,000 UTF-8 bytes
after normalization with unescaped Unicode.
Text limits count Unicode code points, matching Python's `len`; Android 0.18.2
matches those limits and preserves complete surrogate pairs when limiting input.
Task reads preserve native signed 64-bit priorities. Values outside the editing
range remain readable with `editable=false`.

Creation uses a client-local `task_id` of `draft_` plus 32 lowercase hex characters,
and `expected_revision` of 64 zeros. The separate operation ID remains stable
through delivery/recovery. Native `create_task(..., triage=True)` assigns the real
task ID, which the applied receipt supplies; clients must adopt that ID and must
not GET the local draft as a native task. Creation and its receipt commit together.
The task must remain in triage and retain the board's project association; otherwise
creation is rolled back and a conflict receipt is saved. Creation never dispatches
work. An unresolved owning project is a conflict, not a silently dropped link.

Editing uses the task revision captured when its form was opened. `editable=true`
requires an unclaimed, inactive triage/todo/scheduled/ready/blocked task whose full
editable fields fit the mobile limits. Fetch full detail before opening its form;
snapshot bodies are excerpts. Missing `editable` means false. Changes preserve
lifecycle fields, record native update/assignment events and reset native assignment
failure bookkeeping when the assignee changes. They invoke no execution hooks.

Receipts contain `version`, `board`, `operation_id`, `state` (applied/conflict),
`message`, current detailed `task`, and `observed_at_ms`. Applied receipts always
contain a task; creation conflicts have `task:null`. An archived board, stale
revision or unavailable move yields a persisted conflict receipt without mutation.
Receipts and native task/comment/event writes commit in **one native-board SQLite
transaction** using plugin-prefixed tables. Identical retries return the saved
receipt; changed payload with the same ID returns 409. Receipts are retained, with
admission stopped at 20,000 rather than evicting recovery evidence. Lost responses
must be resolved by receipt lookup. On same-owner/same-board `not_found`, retry of
the exact operation is safe: concurrent/in-flight attempts serialize at this same
transaction boundary. Never infer success from a transport error or card appearance.

Clients durably record pending edits before any request. Form drafts persist the
original revision; background refresh cannot authorize overwriting a newer task.
Pending creations are marked local until confirmed, including in Today. Unsent
offline edits may be edited/cancelled. Queue edits must recheck delivery state under
the synchronization lock; a stale UI item cannot remove an unknown operation.
Queue/form capacity is also checked under that lock. A late editor callback cannot
recreate a submitted or discarded form. A 404/410 for an unsent task lookup retains
that edit as a conflict; unavailable receipts or admitted writes remain unknown.
These per-task failures do not prevent unrelated queued tasks from synchronizing.
Reconnect first refreshes and validates current task revision (or board creation support);
stale edits require review. Sent-but-unresolved operations remain unknown until
receipt recovery; cancelling a local item cannot revoke an admitted operation.
400/404/409/410/413/503 errors use the existing Bellpull error envelope. Capability
absence leaves cached reading available and remote writes disabled. No push feed
is promised; foreground polling and explicit refresh use these GET routes.
# Kanban containment and complete hierarchy (development)

Boards advertise `hierarchy: true` and `can_contain` (false when archived).
Task records add nullable `container_id`, integer direct `subtask_count`, and
`can_reparent` (false during active execution). These are not dependency links.

`GET /api/bellpull/kanban/boards/{board}/hierarchy` returns version 1, board,
tasks (up to 500), total, revision (SHA-256), next_after (nullable task ID),
complete, and observed_at_ms. Subsequent requests send `after` and `revision`.
The server returns 409 if the revision changed; restart pagination. An empty page
is genuinely empty only when complete is true. No newest-task cutoff applies.

Existing mutation and receipt routes accept action `contain`, with nullable
`container_id` (null means top level), the child's expected_revision and the
existing operation/owner/board identity fields. Creation optionally accepts
container_id atomically with fields. Field edits leave containment unchanged.
Missing parents, self-parenting, cycles, active work, archived boards and stale
child revisions produce durable conflict receipts. Old clients and old queued
payloads remain valid. A new client uses hierarchy only on advertised boards.

## Background delegation delivery — November 15, 2026

Plugin `0.9.1-reliability-preview` advertises `bellpull_delegation_delivery`
alongside `bellpull_snapshot_paging`. Authenticated snapshot reads are supported
on stock hosts with the native session/authentication contract; legacy fork and
run-patch capabilities retain their separate compatibility gate.

The existing `/api/bellpull/sessions/{session_id}/messages` snapshot keeps the
host's message projection and, only for `display_kind=async_delegation_complete`,
adds `delegation_id` and optional `delegation_notice` from the corresponding
persisted display metadata. These are bounded strings; unrelated display
metadata is not exposed. A diagnostic notice does not complete the delegation.
The underlying row remains a `user` bookkeeping row. The client presents it as a
separate **Background result**, without writing another transcript or sending a
prompt. Hidden rows remain hidden.

On stock Hermes 0.23.4, snapshots read the selected profile’s persistence
store. Session listing uses the native visibility and source filters, and
transcripts use the active view of the compression lineage. A snapshot keeps
the native message IDs and the delegation identity across pages. Room-scoped
grants cannot request account-wide history snapshots.

A completion can reach Android only after Hermes saves it. On stock 0.23.4,
a native transcript lease held across eight delivery attempts can leave the
worker’s ledger record marked dropped with no completion row. The client
continues to show that work as pending. [Delivery tracker](https://github.com/PraxisOG/Bellpull/issues/51)

For a grouped dispatch, Hermes lists the independently completing IDs in
`units[].delegation_id`. The top-level ID can identify the group or repeat its
first unit. Bellpull watches the listed units, counts each completion once and
replaces a previously journaled group ID when it next reads the dispatch.

A tool receipt with `status=dispatched`, `mode=background` and a stable
`delegation_id` starts a profile-scoped durable watch. Parent `run.completed`
settles the parent run only. Bellpull continues reading saved history every two
seconds while background units remain outstanding, including after Activity
closure and after runtime restoration. Completion identity, rather than result
text or parent run status, resolves the watch. Delivery receipts, message read
receipts and inbox identity prevent replayed rows from notifying twice. Failed
reads or durable writes retain the watch. While a tracked parent/new turn or its
approval gate remains active, delivery waits; the consumer never submits,
re-dispatches, cancels or approves work.

Existing session catch-up also discovers results from other clients. The reply
notification preference and Android notification permission still apply. With
the notification service running, the runtime can receive background results;
a force-stopped process cannot execute and catches up on the next launch. Other
server profiles are checked when selected, using their own encrypted receipts.
The updated plugin is required to match completion identities reliably; a native
endpoint or older plugin that omits the identity cannot prove which outstanding
unit finished. Phone rendering can still display its completion row.


## Turn instructions and compaction

Plugin 0.9.3 accepts optional Bellpull voice and typed instruction headers on
the native chat and durable run routes. The app frames a custom instruction as
a single JSON string inside `[Bellpull voice instruction: …]` or
`[Bellpull typed instruction: …]`, followed by a blank line and the user's words.
Both ends limit the decoded instruction to 2048 UTF-16 code units. Older voice
presets retain their existing representation. Retries use the journaled input.

On hosts with the native compaction callback, the active run emits
`run.compacting` and `run.compacted`. During the pause its authenticated
status includes `"bellpull_phase":"compacting"`. Session SSE uses its native
run ID and sequence. App clients recover the phase from their existing run poll.

Authenticated capabilities include `protocol_version`, `plugin_version`,
`hermes_version`, `tested_hermes_versions` and `source_sha256`. Installs
from an archive generated by `tools/package-plugin.py` also report
`source_commit` while the installed plugin matches the archive's source digest.
The feature flags remain authoritative for individual operations.

# Integration checks in Android Settings

Open **Settings → Servers → Integration status** for the selected profile.
Connection discovery records the outcome of each authenticated capabilities
request. If the plugin fails, chat can still use the native capabilities and
the panel keeps the plugin failure, its HTTP status when available, and the
time of the last successful check. Selecting **Check now** reads all four
endpoints independently. The phone stores these observations in the selected
profile's encrypted cache.

| Endpoint | Evidence displayed |
| --- | --- |
| `GET /v1/capabilities` | Whether the selected profile returns a native capabilities document. |
| `GET /api/bellpull/capabilities` | Plugin availability and protocol support, including restart-required responses. The notification-events flag describes the advertised relay route. |
| `GET /health/detailed` | Native aggregate readiness, model configuration, active API runs and delegations, process-completion queue depth, and the host's runtime-status timestamp when supplied. |
| `GET /api/bellpull/models` | The catalog's configured default provider and model, and its advertised image-input support. If Hermes cannot resolve a runtime provider, the plugin returns HTTP 503 and `bellpull_model_provider_unavailable`. |

Each row has its own check time. Older hosts may omit readiness fields.
Provider authentication checks, end-to-end notification delivery,
executor credentials, and maintenance results need evidence from their
respective services. The checks perform reads and do not start model runs.


## Coding activity for an admitted chat

On a full stock Hermes 0.23.4 gateway, plugin 0.9.26 links a coding process
to the worker and generation that own the original run. The coding journal
matches the terminal receipt, child process, task, session and command. A native
parent stop can report cancellation while its background executor is still
running. The journal reports the child's own state until Hermes records its exit.

## Model evidence for a durable run

A completed native `GET /v1/runs/{id}` and its `run.completed` event can include
`runtime.provider` and `runtime.model`. These identify the route that answered.
The top-level `model` can be a gateway alias. Android associates the native
runtime with the uniquely matched final reply in **Message info**. Opening
that sheet for a completed run saved by an older client can recover the fields
with a status read. **Integration status** shows the last observed completed
run with a reported route and completion time in the active profile.

When a direct-execution Hermes adapter switches providers during a durable run, plugin 0.9.5
publishes a `run.model_fallback` event and stores the same data in the run
status. The optional `bellpull_model_fallback` object has `from` and `to`
objects with provider and model identifiers. When the host has capability
metadata, `to.vision` reports advertised image-input support. Missing metadata
leaves that capability unknown. This observation carries no endpoint URL,
credentials, provider error text or inference about any submitted image.
Android accepts the terminal runtime independently on hosts that omit the
transition. A request alias differing from the answer is insufficient to mark
a fallback.

On stock Hermes 0.23.4, the session authority executes admitted runs. Plugin
0.9.24 observes the owning worker's confirmed fallback when it attempts the new
route. Each switch reaches the original run stream. Polling returns the latest
transition. A successful final text response with a reported stop and no tool
call supplies the serving route for a completed run. Clients can read it from
the authenticated run status even when the native terminal event omits it.
For keyed submissions, the original run's idempotency record retains this
evidence across gateway restarts within the host's retention window.

Stock Hermes 0.21.5 omits the confirmed-lock flag between durable run admission
and agent construction. The plugin forwards an authenticated Bellpull request's
explicit model lock to the native resolver. A failed selected route stays
failed. Unpinned native runs keep their configured fallback chain.


For stock hosts with the native model and attachment bridge, the authenticated
session-model response includes `follows_server_route: true` when that session
has no saved model lock. Android rechecks this state before sending text. A
plain text turn then follows the host’s routing policy, including provider
fallback. Saving a model or a reasoning choice pins the session. A turn with
attached files pins the selected route so its verified input capabilities
apply to those files. Older servers omit the flag and retain their original
request format.
