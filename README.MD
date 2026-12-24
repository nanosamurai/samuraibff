# samuraibff

Clojure BFF (backend-for-frontend) for the **nanosamur.ai** solution.

This repo contains:

* **Backend** (Clojure): HTTP/WS API + orchestration
* **UI** (ClojureScript): browser UI
* **Electron app (Windows-first)**: wraps the UI and can capture mic + (best-effort)
  system output audio

## Architecture (high level)

```mermaid
flowchart LR
    subgraph Client
        Browser["Browser UI\n(ClojureScript)"]
        Electron["Electron app\n(Windows-first)"]
    end

    subgraph SamuraiBFF["SamuraiBFF (this repo)"]
        HTTP[HTTP /api + /auth]
        WSAudio[ws/audio]
        WSEvents[ws/events]
    end

    subgraph Xamurai["xamurai (Python services)"]
        RTService["rtservice\n(Faster-Whisper + pyannote)"]
        QwenRT["qwen-rtservice\n(Qwen3-ASR + ForcedAligner + pyannote)"]
        WhisperXWorker["whisperx_worker\n(WhisperX + pyannote refinement)"]
        RecorderWorker["recorder_worker\n(session WAV)"]
        FinalizerWorker["finalizer_worker\n(WhisperX + pyannote final transcript)"]
    end

    Browser -->|HTTP /api + /auth| HTTP
    Browser -->|"WS audio\nWebSocket /ws/audio\nPCM16LE mono 16kHz"| WSAudio
    Browser ---|"WS events\nWebSocket /ws/events\nJSON events"| WSEvents

    Electron -->|HTTP /api + /auth| HTTP
    Electron -->|"WS audio\nWebSocket /ws/audio\nPCM16LE mono 16kHz"| WSAudio
    Electron ---|"WS events\nWebSocket /ws/events\nJSON events"| WSEvents

    SamuraiBFF -->|"bounded gRPC track\nfaster-whisper"| RTService
    SamuraiBFF -->|"bounded gRPC track\nqwen"| QwenRT

    subgraph Kafka["Kafka"]
        KafkaBroker[(Kafka broker)]
    end

    SamuraiBFF -->|"produce protobuf AudioChunk\ntopic: audio.raw"| KafkaBroker
    SamuraiBFF -->|"produce compacted JSON\ntopic: sessions.meta"| KafkaBroker
    SamuraiBFF -->|"uploaded file stored in S3\ntopic: recordings.uploaded"| KafkaBroker

    KafkaBroker -->|"consume protobuf RefinedEvent\ntopic: transcripts.refined"| SamuraiBFF
    KafkaBroker -->|"consume JSON (file not converted)\ntopic: recordings.upload_failed"| SamuraiBFF
    KafkaBroker -->|"consume\ntopic: audio.raw"| WhisperXWorker
    WhisperXWorker -->|"produce protobuf RefinedEvent\ntopic: transcripts.refined"| KafkaBroker

    KafkaBroker -->|"consume\ntopic: audio.raw"| RecorderWorker
    KafkaBroker -->|"consume (FFmpeg conversion)\ntopic: recordings.uploaded"| RecorderWorker
    RecorderWorker -->|"produce protobuf RecordingFinished\ntopic: recordings.finished"| KafkaBroker
    RecorderWorker -->|"produce JSON\ntopic: recordings.upload_failed"| KafkaBroker

    KafkaBroker -->|"consume\ntopic: recordings.finished"| FinalizerWorker
    FinalizerWorker -->|"produce protobuf SessionTranscript\ntopic: transcripts.final"| KafkaBroker

    KafkaBroker -->|"consume + persist\ntopic: transcripts.refined"| Persistor["samuraipersistor\n(Postgres writer)"]
    KafkaBroker -->|"consume + persist\ntopic: transcripts.final"| Persistor
    Persistor -->|persist| Postgres[(Postgres)]
    SamuraiBFF -->|query| Postgres
```

Read more:

* `docs/architecture.md`

Closing `/ws/audio` finishes the session's audio input: SamuraiBFF drains the
accepted frames and half-closes every selected realtime request while
`/ws/events` stays open until each selected track reports completion, allowing
its terminal ASR event to arrive before the browser disconnects.

After a normal audio close, the same dispatch loop sends an empty `AudioChunk`
with Kafka header `x-audio-end=true` after the last accepted frame, using the
same producer, `audio.raw` topic and session key/partition. Producer idempotence
preserves ordering on retries. This also drains sessions without `/ws/events`.
The recorder finalizes immediately on this marker; abnormal disconnects and
older producers retain the 30-second idle fallback. The finish API only updates
database status. Refinement ignores the empty marker and retains its idle tail.

Operators register one to four fixed realtime services with
`SAMURAIBFF_GRPC_REALTIME_TRACKS`. The browser receives their stable IDs and a
sanitized capability summary, never service addresses, runtime versions, model
revisions, or model digests, and can select any non-empty subset for a session.
Capability discovery is best-effort: an unavailable provider is marked
unavailable without failing `GET /api/me`. An omitted selection uses the configured
default track, or every configured track when no default is set. The live UI shows each provider's
mode, duration policy, timestamp and speaker-label support, concurrency, and
language count before recording, then labels each selected track and renders
simultaneous results side by side. For enriched providers the summary also
shows how many languages support aligned, diarized finals.

`GET /api/me` omits absent optional identity claims and tenant names. Machine
accounts can discover tracks without an email claim; populated browser-user
claims retain the same response shape.

Authentication works with any OpenID Connect provider; the BFF reads the
login, token and logout URLs from the provider's discovery document. Keycloak
is tested end to end and has optional adapters for creating API keys and
adding people in the app. With another provider, an operator command does
both. See [identity provider](docs/security-auth.md#identity-provider).

API and WebSocket authentication use the Authorization bearer header or the
HttpOnly login cookie. URL tokens are not accepted; programmatic clients must
send the header. Browser and Electron clients continue using the cookie.

The browser session refreshes itself through an HttpOnly refresh cookie
([session refresh](docs/security-auth.md#session-refresh)). WebSockets check the
token only when they open; open sockets are re-checked against the database in
one batched background cycle and close on revocation or after a maximum
duration (4 hours by default). See
[open WebSockets and playback](docs/security-auth.md#open-websockets-and-playback)
for the close codes and settings, and
[token validation and lifetime](docs/security-auth.md#token-validation-and-lifetime)
for claim checks, signing-key refresh, and revocation limits.

Rejected WebSocket handshakes return `Connection: close`. This prevents an HTTP
load balancer from reusing a rejected upgrade connection for a subsequent
request, which http-kit would otherwise interpret as an invalid WebSocket frame.
The raw-socket regression verifies the close header using a generated handshake
nonce, so public-tree secret scanning remains enabled without a fixture exception.

While following the live transcript, the feed scrolls before painting each
message revision, including partials that grow inside an existing bubble.
Scrolling up pauses following until the reader returns near the bottom.
**Highlight updates** flashes changed words without adding inline padding or
negative margins, so enabling it preserves the text's natural line wrapping.

Each DNS-backed realtime track uses separate gRPC `round_robin` channels for
audio streams and capability checks. This lets new streams rotate among ready
replicas independently of the pre-stream checks. Allow for two long-lived
channels per track. The BFF asks each active channel's resolver for updated
addresses every five seconds. The gRPC
and JVM DNS caches can delay visibility beyond that interval. New calls can use
new replicas while already admitted streams continue on their original replica.
Before the BFF forwards audio it waits for the selected replica's
`SESSION_ACCEPTED` response. An unadmitted `REPLICA_FULL` call is retried on a
new RPC, bounded by `SAMURAIBFF_GRPC_ADMISSION_MAX_ATTEMPTS` (default `8`) and
`SAMURAIBFF_GRPC_ADMISSION_TIMEOUT_MS` (default `3000`). Kubernetes should
provide a headless Service and Compose should provide multi-address service
DNS. If every admission attempt receives `REPLICA_FULL`, the audio WebSocket
handshake returns HTTP 503. Clients can back off and retry before sending audio.

## Related repositories / projects (nanosamur.ai)

The Community Edition consists of:

* **SamuraiBFF** (this repo)
* **xamurai** https://github.com/nanosamurai/xamurai
  * xamurai is a monorepo with speech-to-text and speaker diarization services.
* **samuraipersistor** https://github.com/nanosamurai/samuraipersistor
  * persistence service consuming Kafka topics and storing to Postgres.
* **nanosamurai** https://github.com/nanosamurai/nanosamurai
  * public Docker Compose quickstart and operator guidance.
* **nanosamurai-sdk** https://github.com/nanosamurai/nanosamurai-sdk the
  Python client SDK.

## How to run (local dev)

This README documents **local developer workflows only**. This repository owns
its CI checks and service-image publication. For the supported Community Edition
Docker Compose setup, use the
[nanosamurai quickstart](https://github.com/nanosamurai/nanosamurai).

### Backend

```bash
clojure -M:run
```

Default local bind: `127.0.0.1:8000`.

Optional capabilities are off by default and each has its own flag:
`SAMURAIBFF_WORKFLOWS_ONDEMAND_ENABLED` (workflow definitions and on-demand runs),
`SAMURAIBFF_WORKFLOWS_TRIGGERED_ENABLED` (automatic event-triggered workflows)
and `SAMURAIBFF_WEBHOOKS_ENABLED`. `SAMURAIBFF_CE_MODE=false` is deprecated; it
turns on every capability whose flag is not set. See
[Feature flags](docs/ce-feature-flags.md).

### UI (browser)

The browser UI uses the nanosamur.ai logo as its favicon.

Sessions loads one server-side page at a time, newest first. A compact footer
shows the row range, First/Previous/Next/Last controls, and a **Rows** selector for 20
(default), 30, or 50 sessions. The same controls work with mobile cards.
**Show drafts** filters before pagination; changing it or the page size returns
to page one.

Click the **Session**, **Created**, **Started**, **Duration** or **Status**
column header to sort by it; click it again to reverse the order. On mobile,
use the **Sort** list. The BFF sorts all sessions, not only the current page,
and a new sort returns to page one. Sessions without a value in the sorted
column come last. **Duration** shows how long the session recorded (for
example `12:05`) or, for an uploaded file or a re-transcription, the length
of its audio, `—` when there is none (also while the file is converted), and nothing while it is recording. Refresh keeps the current page, and deleting the last row on a
page moves back to the last available page. Failed requests show a retry message.

Access control in the UI (the BFF authorizes every request again; the UI only
hides or disables controls):

* An account that is not set up, pending setup, suspended, or that the BFF
  cannot check sees one message page instead of the app. Logout stays available.
* Sessions has **All**, **My sessions** and **Shared with me** views. Each row
  shows the owner and audience, for example "By you · Private". Delete and
  Record are disabled for sessions you do not own.
* **Share** (session detail, owner only) and **Who can access → Change** (Record)
  open the same dialog: Private, Selected people, or Everyone in the
  organization. Sharing gives read-only access to audio, transcripts and
  results, including live content. Save sends the full audience with its
  revision; if someone changed it meanwhile, the dialog reloads and asks you to
  review. **Copy link** does not give anyone access.
* Record keeps the chosen audience (default Private) until the session is
  created, then saves it. If that save fails, the session stays Private and
  Record shows a notice. Record also lists the webhooks (destination host) and
  workflows (model) that receive a new session.
* Sessions recorded before access control have no known owner: the BFF did
  not store one. They keep the audience they had (everyone in the
  organization) and show "By unknown" / "Owner unknown". Admins manage them:
  rename, delete, **Share** (Private then means only Admins) and assign an
  owner in the Share dialog (a person, or themselves). API keys and the guest
  cannot assign owners.
* Readers of a shared session see the owner and "read-only". They cannot
  rename it, record into it, correct its transcript or enroll speakers from
  it, and they do not see the
  device-local real-time preview. When access ends, the page shows "This
  session is no longer available to you."
* Webhooks and Workflows show **Personal**/**Published** and the owner.
  Members get a view-only list. Builders create Personal items and edit their
  own. Admins choose availability, publish or unpublish, and change defaults
  (published items only).
* API Credentials: Members see an explanation; Builders see their own
  credentials; Admins see all with a **Manager** column. A revoke whose
  sign-in disable is pending shows **Retry disable**.
  * **Personal** keys (Builders and Admins) act as you: what they record is
    yours, appears under My sessions as "via API key …", and you play, share
    or delete it in the UI. Choose whether the key reads only what it records
    or everything you can see. Only you can rotate it.
  * **Organization** keys (Admins) own their sessions. Choose a manager (a
    Builder or Admin, or none = Admins) and who sees new sessions (only the
    manager, or everyone in the organization). **Edit** changes both later.
    The manager plays, shares and deletes the key's sessions.
* Admins get **Administration → People**: add a person (setup email), change
  role, suspend or reactivate, resend the setup email, and retry a pending
  sign-in sync. Adding people needs the Keycloak adapter; otherwise the
  button is off and the operator adds accounts.
* Without authentication (single-user install) everything runs as the guest
  Admin. Sharing, the Sessions views, owner and audience labels, People and
  API Credentials are hidden: there is nobody to share with, and no request
  needs a key.

Install npm deps once:

```bash
npm install
```

Run UI watcher:

```bash
clojure -M:cljs watch app
```

Open:

* http://127.0.0.1:8000/recordings (Sessions)
* http://127.0.0.1:8000/live (Record)
* http://127.0.0.1:8000/upload (Upload, when file uploads are enabled)

### Tests

Run the full unit + integration test suite:

```bash
clojure -X:test
```

Application startup failures exit with status 1 and log bounded exception classes
and code locations. Throwable messages and resolved Integrant configuration are
excluded because they can contain database or identity-provider credentials.
Authentication and HTTP error diagnostics also omit request credentials and
exception payloads. Validation errors return a fixed `invalid-request` message;
unexpected errors return `internal-error`. See
[`docs/security-auth.md`](docs/security-auth.md#error-responses-and-diagnostics)
for the error-response contract and proxy logging requirements.

See `docs/dev-runbook.md` for the lightweight CI test plan (`clojure -X:ci`),
WS integration test prerequisites, proto generation, and nREPL.

### Electron (Windows-first)

Electron connects to an **already-running** backend.
Both development and packaged builds load the UI from that backend, keeping
assets, REST, authentication, recording playback, and WebSockets same-origin.
The desktop shell pins Electron 43.4.0, a supported Electron release line with
Chromium 150; Electron and electron-builder updates are monitored weekly.
The BFF remains responsible for all S3 access; Electron never connects to S3 or
LocalStack directly.
The nanosamur.ai icon is used for the Electron window, Windows executables,
shortcuts, installer, and uninstaller.

The backend defaults to `http://localhost:8000`. Set the canonical API URL for
a different local or cloud deployment before launching Electron:

```powershell
$env:NANOSAMURAI_API_URL = "https://your-nanosamurai.example"
```

Remote origins must use HTTPS. Plain HTTP is accepted only for loopback hosts.

```bash
npm run electron:dev
```

Build Windows artifacts:

```bash
npm run electron:dist
```

Outputs: `dist/electron/`.

Windows Developer Mode (or equivalent symlink privileges) is required for
electron-builder to extract its executable-editing helpers. Local artifacts are
unsigned unless code-signing credentials are configured.

See:

* `docs/electron.md`
* `docs/electron-w1-system-audio-plan.md`

## Docs index

* Documentation policy (where to put docs): `docs/documentation-policy.md`
* Electron: `docs/electron.md`
* Architecture: `docs/architecture.md`
* Dev runbook (local): `docs/dev-runbook.md`
* CI and image publication: `docs/ci-cd.md`
* API docs (OpenAPI/Swagger + REST overview): `docs/api.md`
* WebSocket contracts (`/ws/audio`, `/ws/events`): `docs/ws-contract.md`
* Storage (Postgres + S3): `docs/storage.md`
* Transcripts (realtime/refined/final): `docs/features-transcripts.md`
* Recordings + playback + karaoke: `docs/features-recordings-playback-karaoke.md`
* File uploads (Upload page, `POST /api/sessions/upload`): `docs/features-file-uploads.md`
* Re-transcription (new session from saved audio,
  `POST /api/recordings/{session_id}/retranscribe`): `docs/features-retranscription.md`
* Webhooks + workflows: `docs/features-webhooks-workflows.md`

Workflow transcript triggers select one explicit `trigger.track_id` in addition
to the event type. Settings → Workflows shows a source-track dropdown, and
session workflow choices display that binding. Use separate workflow definitions
for the same prompt on multiple tracks. Recording triggers remain session scoped.
Apply database migration `020-bind-workflows-to-tracks.up.sql` (nanosamurai
`docker/postgres/migrations/`) before deploying this BFF with the matching
automatic workflow routing service and workflow-runner. It binds existing
transcript workflows to `whisperx`; new API requests must specify a track.
* Security + auth: `docs/security-auth.md`
* Ops + observability: `docs/ops-observability.md`

## Final tracks (first spike)

Set `SAMURAIBFF_FINAL_TRACKS` to a comma-separated allowlist of up to four
stable lowercase IDs (default `whisperx`). `/ws/audio` accepts `final_tracks`
as an ordered CSV selection. Omission selects the configured default, falling
back to the first configured ID (normally `whisperx`); explicit IDs must
be configured, unique and nonempty. Multiple final tracks require
`store_recording=true`, and the `final` stage toggle remains authoritative.

BFF saves controls in the tenant-scoped session before accepting audio and
uses that same snapshot on reconnect. It forwards `x-final-tracks` on the
existing audio topic and copies the controls into `sessions.meta.stream_controls`.
`GET /api/recordings/{session_id}` exposes each result's `track_id`, text and
unchanged segment array. Optional `?track_id=<id>` filters final results;
old NULL rows read as `whisperx`. Authorization and shared audio playback
remain tenant scoped. Apply deployment migration 017 before starting this BFF.

The final protobuf only adds `SessionTranscript.track_id = 9`; Java bindings
are generated by the existing Buf build. The existing session status does not prove that every
selected finalizer has completed. Enable multiple final tracks only in local
Community Edition validation until webhook/workflow consumers are migrated.

Docker build contexts exclude `.env` files and scratch worktrees. Integration
fixtures bind test ports to localhost; when running locally set
`TESTCONTAINERS_RYUK_DISABLED=true` and let fixture cleanup stop containers.
## Refinement track contract

Refinement tracks add only `RefinedEvent.track_id = 16`; an empty ID means
`whisperx`. Audio, segment and word message shapes and Kafka keys stay unchanged.


`SAMURAIBFF_REFINEMENT_TRACKS` lists up to four configured IDs (default
`whisperx`). `/ws/audio?refinement_tracks=test-shadow,whisperx` validates the
ordered selection and stores it beside `final_tracks` in `sessions.stream_controls`
before accepting audio. Reconnects use the saved snapshot; old sessions default
to WhisperX. The audio handler copies the same controls to `sessions.meta` and
sends `x-refinement-tracks` on `audio.raw`. The `refined` stage toggle remains
authoritative. Final and refinement selections are independent.

Live refined JSON includes `track_id`, `window_sec`, `window_start_s`,
`window_end_s`, `slice_index` and the existing segment's zero-based
`segment_index` in the fan-out. These identify the existing window/segment;
there is no execution ID or new envelope. The tenant-scoped registry and
BFF-to-BFF callback route remain unchanged. Live buffers keep first deliveries
per track/window/segment and apply their cap per track, with separate session
caches. Saved refinement conversion retains the same track/window identity.
`GET /api/recordings/:session_id?track_id=...` filters both refined and final
records, retaining tenant checks and the existing text/segments JSON shape.

Selection controls and labelled browser tabs are available in spike 3. Current
session status is not a per-track success/failure report. See
`docs/refinement-tracks-spike.md` and `docs/track-selection-ui.md` for validation.

## Track selection and labels

Optional deployment defaults select one track when the caller enables a stage
without specifying its tracks:

| Environment variable | Stage | When unset or blank |
| --- | --- | --- |
| `SAMURAIBFF_DEFAULT_REALTIME_TRACK` | Real-time | All configured realtime tracks |
| `SAMURAIBFF_DEFAULT_REFINEMENT_TRACK` | Refined | First `SAMURAIBFF_REFINEMENT_TRACKS` ID, otherwise `whisperx` |
| `SAMURAIBFF_DEFAULT_FINAL_TRACK` | Final | First `SAMURAIBFF_FINAL_TRACKS` ID, otherwise `whisperx` |

Each value must be one ID in that stage's configured allowlist; BFF rejects
invalid defaults at startup. Defaults do not register or start workers.
Explicit selections win, and disabled stages stay disabled. `GET /api/me`
returns configured IDs in `default_tracks` (`realtime`, `refined`, `final`);
the browser uses them for preselection and live results. The resolved choices
are frozen in the existing session controls at audio admission, including on
reconnect. Changing defaults affects new sessions; existing choices, historical
WhisperX fallback and `primary_track` event semantics are unchanged.

The existing `GET /api/me` returns `async_tracks`: a small list of configured
`stage`, `track_id`, `display_name` and `default_selected` values. This is static
deployment metadata, not worker discovery. `SAMURAIBFF_TRACK_LABELS` optionally
sets labels as JSON, for example
`{"final":{"whisperx":"WhisperX"},"refined":{"whisperx":"WhisperX"}}`.
Each label is 1–100 characters. Unlabelled IDs display as themselves, except
`whisperx`, which displays as `WhisperX`.

At audio admission BFF copies the selected server labels into
`stream_controls.track_labels` and the existing `sessions.meta` event. Reconnects
preserve this snapshot. Client-supplied labels are ignored. No migration, topic,
table, result envelope or transcript JSON shape is added.

Session settings have Real-time, Refined, Final and Recording tabs. Clearing a
stage's last track disables it; re-enabling restores choices. Execution choices
lock at audio start, while New session retains preferences. Alternative-only
selections work independently for final and refinement. Multiple final tracks
require retained audio; refinement alone does not retain recording windows.

Realtime settings are defined by each service through `GetCapabilities`, exposed
in `/api/me`, and rendered per selected track: booleans, integers, and decimals
with two decimal places. The UI submits defaults plus edits as `realtime_settings`;
audio admission freezes these in the existing stream-controls snapshot and
`sessions.meta`. Each service receives its own values in `x-rt-settings`.
The old flat Whisper controls are replaced. See [the WebSocket contract](docs/ws-contract.md)
for the map shape and the deliberately limited SDK validation in this spike.

Live refinement is separated by track. Saved sessions show flat labelled tabs
from selections and actual Postgres rows, preserving missing-result tabs without
inferring failure. Recording playback appears only on Final Transcript tabs;
Follow sits beside the Playback title and uses the Record panel checkbox style.
Playback highlighting uses the selected final track's existing word timing.
Text-only results remain readable without fabricated timing or
speakers. Direct links and reloads preserve the session and nested controls.
Realtime messages without a speaker label retain the `?` avatar and `Unknown`
name, keeping partial text aligned with diarized turns.

## Transcript export

`GET /api/recordings/{session_id}/export?format=srt|vtt|txt|json|docx` downloads
one saved Final or Refined track (`stage`, `track_id`). A final track includes
human corrections unless `version=original`. On the recording detail page, a
download icon opens the same export choices, including the machine output of
a corrected transcript. Readers can export what they can
open. See `docs/features-transcripts.md#export`.

## Transcript corrections

Whoever manages a session can correct the text and speakers of its final
transcripts from the recording page (pencil and person icons on each
segment). Every edit is saved at once as an appended correction with its
author and time; the machine transcript stays unchanged. The page shows the
corrected version; the **Show changes** toggle strikes through the replaced
machine words, highlights the new ones and lists who changed what and when,
with history and Undo. Export and on-demand workflows use the corrected
version. See
`docs/features-transcripts.md#corrections`.

## OpenAI-compatible transcription

`POST /v1/audio/transcriptions` accepts the OpenAI audio transcription request,
so OpenAI clients can transcribe a file with nanosamurai. `model` selects a
configured final track (`whisper-1` = the default final track). The response
waits for the final transcript and returns `json`, `text`, `srt`, `vtt` or
`verbose_json`. See `docs/api.md#openai-compatible-transcription`.

## Workflows

An external workflow runner executes workflows. The recording page and
`POST /api/recordings/{session_id}/workflows/{workflow_id}/runs` start a run
on a stored transcript of a finished session; the BFF produces the job to
Kafka and shows the stored result.

| Environment variable | Default | Meaning |
| --- | --- | --- |
| `SAMURAIBFF_WORKFLOWS_ONDEMAND_ENABLED` | `false` | Enables workflow definitions and on-demand runs. Defaults to `true` when the deprecated `SAMURAIBFF_CE_MODE=false` is set. |
| `SAMURAIBFF_WORKFLOWS_TRIGGERED_ENABLED` | `false` | Enables automatic event-triggered workflows, session workflow selection and live workflow results. Same deprecated default. |
| `SAMURAIBFF_WORKFLOW_PROVIDER_TYPES` | `bedrock` | Comma-separated provider types the workflow editor offers and the API accepts, for example `bedrock,openai_compatible`. |
| `SAMURAIBFF_WORKFLOW_RUN_MAX_BYTES` | `524288` | Maximum encoded size of one on-demand job. Larger runs return `413`. |
| `SAMURAIBFF_KAFKA_TOPIC_WORKFLOW_DISPATCH` | `workflow.dispatch` | Topic for on-demand workflow jobs. |

See [Webhooks + workflows](docs/features-webhooks-workflows.md#run-on-demand)
for source selection, access rules and error codes.
