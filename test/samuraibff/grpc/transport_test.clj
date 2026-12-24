(ns samuraibff.grpc.transport-test
  "Exercise the packaged gRPC transport and generated stubs over loopback TCP."
  (:require [clojure.test :refer [deftest is]]
            [integrant.core :as ig]
            [samuraibff.grpc.client :as grpc]
            [samuraibff.grpc.discovery :as discovery])
  (:import (io.grpc EquivalentAddressGroup Metadata$Key Metadata NameResolver
                    NameResolver$ResolutionResult NameResolverProvider
                    NameResolverRegistry ServerInterceptor ServerInterceptors Status Status$Code)
           (io.grpc.netty NettyServerBuilder)
           (io.grpc.stub StreamObserver)
           (java.net InetSocketAddress)
           (java.util.concurrent TimeUnit)
           (samuraibff.proto AsrEvent AsrType AudioChunk RealtimeASRGrpc$RealtimeASRImplBase
                             RealtimeCapabilities)))

(defn- start-server!
  "Start a synthetic ASR server on loopback; record session headers and cancellation.
  When stall? is true, capability requests wait for their client deadline."
  [id headers cancelled stall? & [rejection]]
  (let [service
        (proxy [RealtimeASRGrpc$RealtimeASRImplBase] []
          (getCapabilities [_ response]
            (when-not stall?
              (.onNext response (-> (RealtimeCapabilities/newBuilder)
                                    (.setProviderProfileId id)
                                    (.setSessionSettingsJson "{}")
                                    (.build)))
              (.onCompleted response)))
          (stream [response]
            (if rejection
              (.onError response (-> Status/RESOURCE_EXHAUSTED (.withDescription rejection) (.asRuntimeException)))
              (.onNext response (-> (AsrEvent/newBuilder)
                                    (.setType AsrType/SESSION_ACCEPTED)
                                    (.setServingInstanceId id)
                                    (.build))))
            (reify StreamObserver
              (onNext [_ chunk]
                (.onNext response (-> (AsrEvent/newBuilder)
                                      (.setSessionId (.getSessionId chunk))
                                      (.setText (str (.getSeq chunk)))
                                      (.setType AsrType/FINAL)
                                      (.build))))
              (onError [_ error] (deliver cancelled (.getCode (Status/fromThrowable error))))
              (onCompleted [_] (.onCompleted response)))))
        interceptor
        (reify ServerInterceptor
          (interceptCall [_ call metadata next-handler]
            (swap! headers conj (.get metadata (Metadata$Key/of "x-session-id" Metadata/ASCII_STRING_MARSHALLER)))
            (.startCall next-handler call metadata)))]
    (-> (NettyServerBuilder/forAddress (InetSocketAddress. "127.0.0.1" 0))
        (.addService (ServerInterceptors/intercept service (into-array ServerInterceptor [interceptor])))
        (.build)
        (.start))))

(defn- stop-server!
  "Stop a test server and wait at most five seconds for its transport threads."
  [server]
  (.shutdownNow server)
  (.awaitTermination server 5 TimeUnit/SECONDS))

(defn- component
  "Create the real BFF client component for a synthetic local service address."
  [address]
  (ig/init-key :samuraibff/grpc-client {:config {:grpc {:rtservice-addr address}}}))

(deftest dns-streaming-metadata-cancellation-and-cleanup-test
  (let [headers (atom [])
        cancelled (promise)
        server (start-server! "local-asr" headers cancelled false)
        client (component (str "localhost:" (.getPort server)))
        track (first (grpc/tracks client))]
    (try
      (is (= "local-asr" (:provider-profile-id (grpc/get-capabilities track 3000))))
      (let [events (atom [])
            completed (promise)
            stream (grpc/start-stream! track {:metadata {"x-session-id" "transport-test"}
                                              :on-next #(swap! events conj %)
                                              :on-complete #(deliver completed true)})]
        (is (= "local-asr" (:serving-instance-id stream)))
        ((:send! stream) (-> (AudioChunk/newBuilder)
                             (.setSessionId "transport-test") (.setSeq 7) (.build)))
        (grpc/close! stream)
        (is (= true (deref completed 3000 ::timeout)))
        (is (= [["transport-test" "7"]]
               (mapv (juxt #(.getSessionId %) #(.getText %)) @events)))
        (is (some #{"transport-test"} @headers)))
      (let [stream (grpc/start-stream! track {:metadata {"x-session-id" "cancel-test"}
                                              :on-error (fn [_] nil)})]
        (grpc/cancel! stream "test cancellation")
        (is (= Status$Code/CANCELLED (deref cancelled 3000 ::timeout))))
      (finally
        (ig/halt-key! :samuraibff/grpc-client client)
        (stop-server! server)))
    (is (.isTerminated (:channel track)))))

(deftest capability-deadline-test
  (let [server (start-server! "stalled" (atom []) (promise) true)
        client (component (str "127.0.0.1:" (.getPort server)))]
    (try
      (is (= Status$Code/DEADLINE_EXCEEDED
             (try
               (grpc/get-capabilities (first (grpc/tracks client)) 150)
               ::unexpected-success
               (catch Exception error (.getCode (Status/fromThrowable error))))))
      (finally
        (ig/halt-key! :samuraibff/grpc-client client)
        (stop-server! server)))))

(defn- resolver-provider
  "Resolve the current loopback server set only on start or an explicit refresh."
  [scheme servers refresh-count]
  (proxy [NameResolverProvider] []
    (isAvailable [] true)
    (priority [] 5)
    (getDefaultScheme [] scheme)
    (newNameResolver [uri _]
      (when (= scheme (.getScheme uri))
        (let [listener* (atom nil)
              publish! (fn []
                         (let [addresses (mapv #(EquivalentAddressGroup.
                                                 (InetSocketAddress. "127.0.0.1" (.getPort %))) @servers)]
                           (.onResult @listener* (-> (NameResolver$ResolutionResult/newBuilder)
                                                    (.setAddresses addresses) (.build)))))]
          (proxy [NameResolver] []
            (getServiceAuthority [] "loopback")
            (start [listener] (reset! listener* listener) (publish!))
            (refresh [] (swap! refresh-count inc) (publish!))
            (shutdown [] nil)))))))

(deftest admission-exhaustion-is-specific-and-bounded
  (doseq [[reason expected-attempts] [["REPLICA_FULL" 2] ["other" 1]]]
    (let [headers (atom [])
          server (start-server! "full" headers (promise) false reason)
          client (component (str "127.0.0.1:" (.getPort server)))]
      (try
        (let [result (try
                       (grpc/start-stream! (first (grpc/tracks client))
                                           {:metadata {"x-session-id" "no-audio"}
                                            :admission-max-attempts 2})
                       (catch Exception e e))]
          (is (= Status$Code/RESOURCE_EXHAUSTED (.getCode (Status/fromThrowable result))))
          (is (= (when (= "REPLICA_FULL" reason) ::grpc/replicas-full) (:type (ex-data result))))
          (is (= expected-attempts (count @headers))))
        (finally
          (ig/halt-key! :samuraibff/grpc-client client)
          (stop-server! server))))))

(defn- admit-replica!
  "Open and close one stream on the supplied test track and return its serving replica ID."
  [track]
  (let [stream (grpc/start-stream! track {:metadata {"x-session-id" "paired"}})]
    (try
      (:serving-instance-id stream)
      (finally (grpc/close! stream)))))

(deftest healthy-channel-discovers-a-replica-and-keeps-its-existing-stream
  (let [[first-server second-server :as servers]
        (mapv #(start-server! % (atom []) (promise) false) ["a" "b"])
        members (atom [first-server])
        refresh-count (atom 0)
        factory (discovery/refreshing-factory (resolver-provider "dns" members refresh-count) 25)
        client (with-redefs [discovery/dns-factory (constantly factory)]
                 (component "dns:///members.test:50052"))
        track (first (grpc/tracks client))]
    (try
      (let [event (promise)
            stream (grpc/start-stream! track {:metadata {"x-session-id" "held"} :on-next #(deliver event %)})]
        (try
          (is (= "a" (:serving-instance-id stream)))
          (swap! members conj second-server)
          (is (= "b" (loop [remaining 80]
                       (let [id (admit-replica! track)]
                         (if (or (= id "b") (zero? remaining))
                           id
                           (do (Thread/sleep 25) (recur (dec remaining))))))))
          ((:send! stream) (-> (AudioChunk/newBuilder) (.setSessionId "held") (.setSeq 9) (.build)))
          (is (= "9" (some-> (deref event 1000 nil) .getText)))
          (finally (grpc/close! stream))))
      (reset! members [second-server])
      ;; Allow two refreshes so the first publication after removal has completed.
      (let [required (+ 2 @refresh-count)]
        (loop [remaining 80]
          (when (and (< @refresh-count required) (pos? remaining))
            (Thread/sleep 25)
            (recur (dec remaining))))
        (is (>= @refresh-count required))
        (is (= #{"b"} (set (repeatedly 8 #(admit-replica! track))))))
      (finally
        (ig/halt-key! :samuraibff/grpc-client client)
        (doseq [server servers] (stop-server! server))))
    (let [after-halt @refresh-count]
      (Thread/sleep 100)
      (is (pos? after-halt))
      (is (= after-halt @refresh-count)))))

(deftest round-robin-service-provider-test
  (let [servers (mapv #(start-server! % (atom []) (promise) false) ["replica-a" "replica-b"])
        registry (NameResolverRegistry/getDefaultRegistry)
        provider (resolver-provider "transport-test" (atom servers) (atom 0))]
    (.register registry provider)
    (try
      (let [client (component "transport-test:///replicas")
            track (first (grpc/tracks client))]
        (try
          (is (= #{"replica-a" "replica-b"}
                 (loop [attempt 0 seen #{}]
                   (if (or (= 2 (count seen)) (= attempt 40))
                     seen
                     (let [id (:provider-profile-id (grpc/get-capabilities track 3000))]
                       (Thread/sleep 25)
                       (recur (inc attempt) (conj seen id)))))))
          (let [admit! #(admit-replica! track)]
            (is (= #{"replica-a" "replica-b"}
                   (loop [remaining 40 seen #{}]
                     (if (or (= 2 (count seen)) (zero? remaining))
                       seen
                       (let [id (admit!)]
                         (Thread/sleep 25)
                         (recur (dec remaining) (conj seen id))))))
                "Both stream transports must be ready before checking distribution")
            (is (= {"replica-a" 4 "replica-b" 4}
                   (frequencies (repeatedly 8 #(do (grpc/get-capabilities track 3000)
                                                   (admit!)))))
                "A capability check before every stream must not consume alternating audio turns"))
          (finally (ig/halt-key! :samuraibff/grpc-client client)))
        (is (.isTerminated (:channel track)))
        (is (.isTerminated (:capability-channel track))))
      (finally
        (.deregister registry provider)
        (doseq [server servers] (stop-server! server))))))
