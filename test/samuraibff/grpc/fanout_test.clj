(ns samuraibff.grpc.fanout-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [jsonista.core :as json]
   [samuraibff.grpc.client :as grpc]
   [samuraibff.grpc.fanout :as fanout])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(deftest fanout-labels-and-completes-independent-tracks-test
  (let [clients {:tracks [{:id "faster"} {:id "qwen"}]}
        observed (atom [])
        metadata (atom {})
        completed (CountDownLatch. 2)]
    (with-redefs [grpc/get-capabilities
                  (fn [client _]
                    {:provider-profile-id (str (:id client) "-profile")})
                  grpc/start-stream!
                  (fn [client handlers]
                    (swap! metadata assoc (:id client) (get-in handlers [:metadata "x-rt-settings"]))
                    {:track-id (:id client)
                     :send! (fn [chunk]
                              ((:on-next handlers) {:source (:id client) :chunk chunk}))
                     :complete! (fn []
                                  ((:on-complete handlers)))
                     :error! (fn [error]
                               ((:on-error handlers) error))})]
      (let [running (fanout/start!
                     clients
                     {:on-next #(swap! observed conj %)
                      :on-error (fn [_ _] nil)
                      :on-complete (fn [_] (.countDown completed))}
                     {:buffer-size 2 :realtime-settings {:faster {:window_sec 4 :partial_enable false}
                                                         :qwen {:example 1}}})]
        (is (= {"faster" {"window_sec" 4 "partial_enable" false} "qwen" {"example" 1}}
               (update-vals @metadata json/read-value)))
        (is (= [] (fanout/offer! running :audio)))
        (fanout/complete! running)
        (is (.await completed 2 TimeUnit/SECONDS))
        (is (= #{["faster" true "faster-profile"]
                 ["qwen" false "qwen-profile"]}
               (->> @observed
                    (map (juxt :track :primary? :provider-profile-id))
                    set)))))))

(deftest full-track-queue-does-not-block-healthy-track-test
  (testing "one stalled downstream track is canceled without dropping the peer"
    (let [clients {:tracks [{:id "faster"} {:id "qwen"}]}
          qwen-entered (CountDownLatch. 1)
          release-qwen (CountDownLatch. 1)
          faster-sent (CountDownLatch. 3)
          canceled (atom [])]
      (with-redefs [grpc/get-capabilities (fn [client _] {:provider-profile-id (:id client)})
                    grpc/start-stream!
                    (fn [client _handlers]
                      {:track-id (:id client)
                       :send! (fn [_chunk]
                                (if (= "qwen" (:id client))
                                  (do
                                    (.countDown qwen-entered)
                                    (.await release-qwen 2 TimeUnit/SECONDS))
                                  (.countDown faster-sent)))
                       :complete! (fn [] nil)
                       :error! (fn [_] nil)})
                    grpc/cancel! (fn [stream _reason]
                                   (swap! canceled conj (:track-id stream)))]
        (let [running (fanout/start! clients {} {:buffer-size 1})]
          (is (= [] (fanout/offer! running :first)))
          (is (.await qwen-entered 1 TimeUnit/SECONDS))
          (is (= [] (fanout/offer! running :second)))
          (Thread/sleep 50)
          (is (= ["qwen"] (fanout/offer! running :third)))
          (.countDown release-qwen)
          (is (.await faster-sent 2 TimeUnit/SECONDS))
          (is (= ["qwen"] @canceled))
          (fanout/cancel! running "test complete"))))))

(deftest failed-peer-admission-releases-already-admitted-tracks
  (let [cancelled (promise)]
    (with-redefs [grpc/get-capabilities (constantly {})
                  grpc/start-stream! (fn [track _]
                                       (if (= "full" (:id track))
                                         (throw (ex-info "full" {:type ::grpc/replicas-full}))
                                         {:track-id (:id track)}))
                  grpc/cancel! (fn [stream _] (deliver cancelled (:track-id stream)))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"full"
                            (fanout/start! {:tracks [{:id "available"} {:id "full"}]} {} {})))
      (is (= "available" (deref cancelled 1000 ::timeout))))))

(deftest selected-track-starts-without-unselected-peers-test
  (let [clients {:tracks [{:id "faster"} {:id "qwen"}]}
        started (atom [])]
    (with-redefs [grpc/get-capabilities (fn [client _] {:provider-profile-id (:id client)})
                  grpc/start-stream! (fn [client _handlers]
                                       (swap! started conj (:id client))
                                       {:track-id (:id client)
                                        :send! (fn [_] nil)
                                        :complete! (fn [] nil)
                                        :error! (fn [_] nil)})]
      (let [running (fanout/start! clients {} {:track-ids ["qwen"]})]
        (is (= ["qwen"] @started))
        (is (= [{:id "qwen" :primary? true}]
               (mapv #(select-keys % [:id :primary?]) (:tracks running))))
        (fanout/cancel! running "test complete")))))
