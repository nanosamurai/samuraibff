(ns samuraibff.ws.audio
  "WebSocket handler for ingesting audio frames from the browser.

  This endpoint is responsible only for:
  - upgrading a connection to WS at `/ws/audio`
  - receiving *binary* frames (PCM16LE mono)
  - pushing frames into the per-session `ws.registry` audio channel

  The corresponding `/ws/events` endpoint is responsible for streaming JSON
  events to the frontend.

  Tenant isolation and ownership:
  - When auth is required, the session must already exist (created via `POST /api/sessions`).
  - Only the active owner of the session may send audio; shared readers and
    other tenants are rejected **before WS upgrade** with a 403 response.
  - The access token is checked only before upgrade. Open sockets are
    re-checked in the background and close when the owner is suspended or
    loses access, or at the maximum duration (see `samuraibff.ws.access`)."
  (:require
   [clojure.string :as str]
   [org.corfield.logging4j2 :as log]
   [org.httpkit.server :as http]
   [samuraibff.db.sessions :as db.sessions]
   [samuraibff.grpc.client :as grpc.client]
   [samuraibff.kafka.producer :as kafka.producer]
   [samuraibff.sessions.meta :as sessions.meta]
   [samuraibff.stream-controls :as stream-controls]
   [samuraibff.access.watch :as watch]
   [samuraibff.ws.access :as ws.access]
   [samuraibff.ws.auth :as ws.auth]
   [samuraibff.ws.registry :as ws.registry]
   [samuraibff.ws.tenant :as ws.tenant])
  (:import
   (java.nio ByteBuffer)))

(def ^:private default-sample-rate
  "Default sample rate for PCM16 audio when not specified by the client."
  16000)

(defn- parse-int
  "Parse integer from string-like input.

  Returns default on parse failure."
  [s default]
  (if (some? s)
    (try (Integer/parseInt (str s))
         (catch Exception _ default))
    default))

(defn- bad-request
  "Return a small JSON 400 response.

  Inputs:
  - message string

  Returns: Ring response."
  [message]
  {:status 400
   :headers {"content-type" "application/json"}
   :body (str "{\"ok\":false,\"message\":" (pr-str (str message)) "}")})

(defn handler
  "Return a Ring handler that upgrades `/ws/audio` connections and ingests binary
  audio frames.

  Auth:
  - If [:auth :required?] is true, the request must include a valid access token
    (Authorization header or auth cookie) or it is rejected with 403.

  Query parameters:
  - session_id   (required) string
  - lang         (optional) string
  - sample_rate  (optional) integer (defaults to 16000)

  Output selection:
  - realtime=true|false
  - realtime_tracks=track-a,track-b
  - refined=true|false
  - final=true|false
  - store_recording=true|false

  Optional refined knob:
  - refinement_window_sec (double)

  - realtime_settings: JSON object keyed by track ID, forwarded through x-rt-settings

  Dependencies:
  - `:config`      (required)
  - `:ws-registry` (required)
  - `:grpc`        (required) – passed through to start the gRPC stream"
  [{:keys [config ws-registry grpc db] :as deps}]
  (fn [{:keys [params] :as request}]
    (let [session-id (let [val (or (get params :session_id) (get params "session_id"))]
                       (when (and val (not (str/blank? (str val)))) (str val)))
          lang (str (or (get params :lang) (get params "lang") ""))
          sample-rate (parse-int (or (get params :sample_rate) (get params "sample_rate"))
                                 default-sample-rate)]
      (if-not session-id
        {:status 400
         :headers {"content-type" "application/json"}
         :body "{\"error\":\"session_id is required\"}"}
        (let [{:keys [ok? response user]} (ws.auth/require-auth-or-continue config request)
              authorization (when ok?
                              (ws.access/authorize-upgrade config (:ds db) request user session-id :manage))
              tenant-id (:tenant-id authorization)]
          (cond
            (not ok?)
            response

            (not (:ok? authorization))
            (:response authorization)

            :else
            (try
              (let [socket-watch (ws.access/watch-socket (watch/for-deps deps) config
                                                         (:principal authorization) session-id :manage)
                    _ (ws.tenant/assert-session-access! config ws-registry tenant-id session-id)
                    available-realtime-tracks (mapv :id (grpc.client/tracks grpc))
                    requested-controls (stream-controls/with-track-labels
                                         (stream-controls/parse-and-validate
                                          params available-realtime-tracks
                                          (or (:final-tracks config) ["whisperx"])
                                          (or (:refinement-tracks config) ["whisperx"])
                                          (:default-tracks config))
                                         config)
                    ds (:ds db)
                    _ (when-not ds
                        (throw (ex-info "Database unavailable" {:type :samuraibff.ws/db-unavailable})))
                    tenant-uuid (java.util.UUID/fromString (str tenant-id))
                    session-uuid (java.util.UUID/fromString session-id)
                    controls (db.sessions/activate-session-on-audio-start-with-controls!
                              ds tenant-uuid session-uuid requested-controls)
                    session-opts {:lang lang
                                  :sample-rate sample-rate
                                  :want-realtime? (:realtime controls)
                                  :realtime-track-ids (:realtime_tracks controls)
                                  :want-refined? (:refined controls)
                                  :want-final? (:final controls)
                                  :store-recording? (:store_recording controls)
                                  :realtime-settings (:realtime_settings controls)
                                  :kafka-headers (stream-controls/kafka-headers controls)}
                    session (ws.tenant/assert-session-access!
                             config ws-registry tenant-id session-id
                             session-opts)]

                (kafka.producer/send-sessions-meta!
                 (:kafka-producer ws-registry) session-id
                 (assoc (sessions.meta/resolve-admission-meta! config ds tenant-uuid session-uuid)
                        :stream_controls controls)
                 {:tenant-id tenant-id})
                (ws.registry/start-rt! ws-registry grpc session)

                (http/as-channel
                 request
                 ((:wrap socket-watch)
                  {:on-open (fn [_ch]
                               (ws.registry/mark-audio-connected! ws-registry session)
                               (log/info "WS /ws/audio connected" {:session-id session-id
                                                                   :tenant-id (:tenant-id session)}))
                    :on-receive (fn [_ payload]
                                  (cond
                                    (instance? ByteBuffer payload)
                                    (let [buf ^ByteBuffer payload
                                          arr (byte-array (.remaining buf))]
                                      (.get buf arr)
                                      (ws.registry/offer-audio! ws-registry session arr))

                                    (bytes? payload)
                                    (ws.registry/offer-audio! ws-registry session payload)

                                    :else
                                    (do
                                      (log/warn "Non-binary frame received on /ws/audio" {:session-id session-id
                                                                                          :received (str (type payload))})
                                      false)))
                    :on-close (fn [_ch status]
                                (log/info "WS /ws/audio closed" {:session-id session-id
                                                                 :tenant-id (:tenant-id session)
                                                                 :status status})
                                (ws.registry/mark-audio-disconnected! ws-registry session (= :normal status)))})))
              (catch clojure.lang.ExceptionInfo e
                (let [{:keys [type]} (ex-data e)]
                  (case type
                    :samuraibff.stream-controls/invalid-controls (bad-request "invalid-stream-controls")
                    :samuraibff.ws/db-unavailable {:status 503 :body "db-unavailable"}
                    ::grpc.client/replicas-full {:status 503 :body "realtime-capacity-exhausted"}
                    :samuraibff.ws/missing-tenant-id (ws.tenant/forbidden-response "missing-tenant-id")
                    :samuraibff.ws/unknown-session (ws.tenant/forbidden-response "unknown-session")
                    (throw e)))))))))))
