(ns samuraibff.grpc.fanout
  "Bounded, failure-isolated fan-out to peer RealtimeASR services."
  (:require
   [clojure.core.async :as async]
   [jsonista.core :as json]
   [org.corfield.logging4j2 :as log]
   [samuraibff.grpc.client :as grpc]))

(defn- discover-capabilities
  "Best-effort capability handshake for one configured realtime track."
  [track-client]
  (try
    (grpc/get-capabilities track-client 2000)
    (catch Exception e
      (log/warn e "Realtime capability handshake failed" {:track (:id track-client)})
      nil)))

(defn- start-track!
  "Start one realtime stream and its independent bounded forwarding thread."
  [track-client primary? buffer-size metadata admission-options handlers]
  (let [track-id (:id track-client)
        capabilities (discover-capabilities track-client)
        provider-profile-id (:provider-profile-id capabilities)
        input (async/chan (async/buffer buffer-size))
        active? (atom true)
        stream* (atom nil)
        on-next (:on-next handlers)
        on-error (:on-error handlers)
        on-complete (:on-complete handlers)
        stream
        (grpc/start-stream!
         track-client
         (merge
          admission-options
          {:metadata metadata
           :on-next (fn [event]
                      (when on-next
                        (on-next {:track track-id
                                  :primary? primary?
                                  :provider-profile-id provider-profile-id
                                  :event event})))
           :on-error (fn [error]
                       (when (compare-and-set! active? true false)
                         (async/close! input))
                       (when on-error
                         (on-error track-id error)))
           :on-complete (fn []
                          (reset! active? false)
                          (async/close! input)
                          (when on-complete
                            (on-complete track-id)))}))]
    (reset! stream* stream)
    (async/thread
      (loop []
        (if-let [audio-chunk (async/<!! input)]
          (do
            (try
              ((:send! stream) audio-chunk)
              (catch Exception e
                (when (compare-and-set! active? true false)
                  (grpc/cancel! stream "realtime track send failed")
                  (async/close! input)
                  (when on-error
                    (on-error track-id e)))))
            (when @active?
              (recur)))
          (when @active?
            (grpc/close! stream)))))
    {:id track-id
     :primary? primary?
     :capabilities capabilities
     :input input
     :active? active?
     :stream stream*}))

(defn cancel!
  "Cancel every active realtime track immediately during session teardown."
  [{:keys [tracks]} reason]
  (doseq [{:keys [input active? stream]} tracks]
    (when (compare-and-set! active? true false)
      (grpc/cancel! @stream reason))
    (async/close! input))
  nil)

(defn start!
  "Start the selected operator-configured realtime tracks.

  Inputs:
  - grpc-component: configured peer clients from `samuraibff.grpc.client`
  - handlers: `:on-next`, `:on-error`, and `:on-complete` callbacks
  - options: `:buffer-size` positive integer, optional gRPC `:metadata`, and
    optional `:track-ids`. Omission selects every configured track.

  Returns a fan-out map accepted by `offer!`, `complete!`, and `cancel!`."
  [grpc-component handlers
   {:keys [buffer-size metadata track-ids realtime-settings admission-timeout-ms admission-max-attempts]}]
  (let [configured-track-clients (grpc/tracks grpc-component)
        requested-track-ids (when (some? track-ids) (set track-ids))
        configured-track-ids (set (map :id configured-track-clients))
        unknown-track-ids (seq (remove configured-track-ids requested-track-ids))
        _ (when unknown-track-ids
            (throw (ex-info "Unconfigured realtime ASR track selected"
                            {:track-ids (vec unknown-track-ids)})))
        track-clients (if (some? requested-track-ids)
                        (filterv #(contains? requested-track-ids (:id %)) configured-track-clients)
                        configured-track-clients)
        size (max 1 (int (or buffer-size 8)))
        admission-options {:admission-timeout-ms admission-timeout-ms
                           :admission-max-attempts admission-max-attempts}]
    (when-not (seq track-clients)
      (throw (ex-info "No realtime ASR tracks are selected" {})))
    {:tracks
     (reduce
      (fn [started track-client]
        (try
          (conj started
                (start-track! track-client (empty? started) size
                              (assoc metadata "x-rt-settings"
                                     (json/write-value-as-string (get realtime-settings (keyword (:id track-client)) {})))
                              admission-options handlers))
          (catch Throwable t
            (cancel! {:tracks started} "peer track admission failed")
            (throw t))))
      [] track-clients)}))

(defn offer!
  "Offer one AudioChunk independently to every active realtime track.

  A full per-track queue cancels only that track. Returns the IDs of tracks
  dropped for backpressure; healthy tracks continue receiving the chunk."
  [{:keys [tracks]} audio-chunk]
  (->> tracks
       (keep
        (fn [{:keys [id input active? stream]}]
          (when (and @active? (not (async/offer! input audio-chunk)))
            (when (compare-and-set! active? true false)
              (grpc/cancel! @stream "realtime track input queue is full")
              (async/close! input))
            id)))
       vec))

(defn complete!
  "Gracefully drain and half-close every active realtime request stream."
  [{:keys [tracks]}]
  (doseq [{:keys [input]} tracks]
    (async/close! input))
  nil)
