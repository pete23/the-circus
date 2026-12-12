(ns the-circus
  "Entry point. Starts the system and waits."
  (:require [the-circus.system :as system])
  (:gen-class))

(defn -main
  "Starts the system and blocks until the JVM is shut down."
  [& _]
  (let [system (system/start (system/config))]
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(system/stop system)))
    @(promise)))
