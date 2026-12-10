(ns samuraibff.grpc.discovery
  "Refresh endpoint membership on live DNS channels, including healthy channels."
  (:import (io.grpc NameResolver NameResolver$Args NameResolver$Factory NameResolver$Listener2
                    NameResolverRegistry SynchronizationContext$ScheduledHandle)
           (java.util.concurrent TimeUnit)))

(defn refreshing-factory
  "Decorate the channel's DNS resolver with a refresh timer on its gRPC scheduler.
  gRPC serializes start, refresh, shutdown and this timer in the same context."
  [^NameResolver$Factory factory interval-ms]
  (proxy [NameResolver$Factory] []
    (getDefaultScheme [] (.getDefaultScheme factory))
    (newNameResolver [uri ^NameResolver$Args args]
      (when-let [^NameResolver resolver (.newNameResolver factory uri args)]
        (let [timer (volatile! nil)]
          (proxy [NameResolver] []
            (getServiceAuthority [] (.getServiceAuthority resolver))
            (start [listener]
              (.start resolver ^NameResolver$Listener2 listener)
              (vreset! timer
                       (.scheduleWithFixedDelay (.getSynchronizationContext args)
                                                #(.refresh resolver)
                                                interval-ms interval-ms TimeUnit/MILLISECONDS
                                                (.getScheduledExecutorService args))))
            (refresh [] (.refresh resolver))
            (shutdown []
              (when-let [^SynchronizationContext$ScheduledHandle handle @timer]
                (.cancel handle))
              (.shutdown resolver))))))))

(defn dns-factory
  "Use gRPC's registered DNS implementation and its normal DNS cache policy."
  []
  (refreshing-factory (.getProviderForScheme (NameResolverRegistry/getDefaultRegistry) "dns") 5000))
