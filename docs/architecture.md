# Architecture (SamuraiBFF in nanosamur.ai)

This document expands on the high-level architecture diagram in the repository
README.

SamuraiBFF is the **canonical API + orchestration layer** for nanosamur.ai.
It provides:

* a browser/Electron UI (ClojureScript)
* HTTP REST endpoints (tenant-scoped)
* WebSockets for audio ingress + event egress
* bounded gRPC fan-out to one or more peer realtime ASR services
* Kafka integration for near-real-time refinement and workflow results

## Interfaces (high level)

### Inbound

* HTTP (Reitit/Ring): `/api/*`, `/auth/*`
* WebSocket audio ingest: `/ws/audio` (binary **PCM16LE mono**, 16kHz)
* WebSocket events: `/ws/events` (JSON)
* Kafka consumers:
  * `transcripts.refined` (protobuf `RefinedEvent`)
  * `workflow.result` (JSON)
  * `recordings.upload_failed` (JSON) – marks an uploaded session failed
    (see `docs/features-file-uploads.md`)
* Internal callbacks (BFF→BFF cross-instance routing):
  * `POST /internal/refined` (`application/x-protobuf`)
  * `POST /internal/workflow-result` (`application/json`)

### Outbound

* gRPC clients: one allowlisted track per peer `RealtimeASR` service
* Kafka producer:
  * `audio.raw` (protobuf `AudioChunk`)
  * `sessions.meta` (compacted, JSON) – routing/config snapshot for downstream services
  * `recordings.uploaded` (protobuf `RecordingFinished`) – uploaded file to convert
  * `workflow.dispatch` (JSON `WorkflowDispatchJob`) – on-demand workflow runs only
* Postgres:
  * session metadata + selected read models needed directly by the BFF/UI
* S3/object storage:
  * speaker enrollment artifacts
  * recordings (playback)

## Related repos/services

The rest of the nanosamur.ai system is spread across multiple repositories.
See README for the authoritative list.

## Realtime track orchestration

Operators register at most four tracks with
`SAMURAIBFF_GRPC_REALTIME_TRACKS=track-id=host:port,...`. The BFF discovers
each peer's fixed capabilities, then gives every track an independent bounded
queue and bidirectional stream. After admission, one slow or failed track can
be canceled while its peers continue. If opening a selected track fails during
admission, the BFF cancels the streams it already opened for that request.

Track addresses are normalized to `dns:///host:port`. Each track owns two
long-lived gRPC channels with independent `round_robin` policies. One carries
audio streams and the other handles capability checks. A capability check
usually precedes every stream. A shared picker can send all checks to one
of two replicas and every audio stream to the other. The BFF closes both
channels on shutdown. A Kubernetes
headless Service or Docker Compose service DNS publishes the replica addresses.
The BFF asks each active channel's resolver to refresh every five seconds,
including while existing connections are healthy. The normal gRPC and JVM
DNS caches apply, so a change can take longer than one refresh interval.
gRPC connects to new addresses and selects a ready subchannel for each new RPC.
A reachable server can still be loading its model.

Opening a stream is an explicit pre-audio operation. The BFF sends
`x-session-id`, waits for `SESSION_ACCEPTED`, and only then returns the stream
to the audio forwarder. If a pod responds with the precise admission signal
`RESOURCE_EXHAUSTED: REPLICA_FULL`, the BFF starts a fresh RPC on the same
round-robin channel. This is safe because the rejected pod has not consumed
audio. The admitted RPC stays pinned to its selected pod until completion;
active streams are never moved. Other failures and any failure after admission
are not retried.

`SAMURAIBFF_GRPC_ADMISSION_TIMEOUT_MS` bounds one handshake (default `3000`)
and `SAMURAIBFF_GRPC_ADMISSION_MAX_ATTEMPTS` bounds full-replica retries
(default `8`). If all attempts receive `REPLICA_FULL`, the audio WebSocket
handshake returns HTTP 503 with body `realtime-capacity-exhausted`. The client
can retry with backoff. Set the attempt limit at least as high as the largest expected replica
count. These bounds are per BFF process; no capacity or tenant state is shared
between BFF replicas.

`GET /api/me` exposes the ordered stable track IDs and a sanitized capability
view to the UI. The capability view includes mode, timestamp, speaker-label and
language support, aligned-and-diarized language codes, sample rate, duration
policy, and concurrency; it deliberately omits
peer endpoints, runtime versions, model revisions, and digests. Discovery is
best-effort, so an unavailable provider is reported as unavailable without
failing the entire endpoint. The live track picker renders these limits before
a session starts.

Each audio session may select a non-empty subset with the `/ws/audio`
`realtime_tracks` control; omission selects the configured default, or every
configured track when no default is set. The BFF validates selections against the operator allowlist and
never accepts endpoints from a client. Selected clients retain operator order,
and the first selected track is marked `primary_track=true` for compatibility
consumers.

The BFF publishes each accepted audio chunk to `audio.raw` once before offering
that same protobuf value to selected active realtime tracks. Adding a realtime model
therefore does not duplicate the Kafka refinement, recording, or finalization
pipeline. Peer services expose the same public `RealtimeASR` contract; the BFF
does not orchestrate model-specific inference calls.
