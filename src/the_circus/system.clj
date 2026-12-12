(ns the-circus.system
  "Reads the system configuration and starts or stops it. The only place, besides the
  component namespaces, that requires Integrant."
  (:require [clojure.java.io :as io]
            [integrant.core :as ig]))

(def ^:private component-namespaces
  "Every namespace that defines an Integrant component. Loaded before init so their
  `init-key` methods exist."
  '[the-circus.xtdb the-circus.registry the-circus.writer the-circus.http])

(defn config
  "Returns the system configuration from `resources/system.edn`, with `overrides`
  merged into each component's options."
  ([] (config {}))
  ([overrides]
   (merge-with merge
               (ig/read-string (slurp (io/resource "system.edn")))
               overrides)))

(defn start
  "Starts the system described by `config`. Returns the running system map."
  [config]
  (run! require component-namespaces)
  (ig/init config))

(defn stop
  "Stops a running `system`."
  [system]
  (ig/halt! system))
