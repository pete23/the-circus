(ns user
  (:require [integrant.repl :as ir]
            [the-circus.system :as system]))

(ir/set-prep! (fn [] (system/config {:the-circus.xtdb/node {:dir nil}})))

(def go "Starts the system in memory." ir/go)
(def halt "Stops the system." ir/halt)
(def reset "Reloads changed namespaces and restarts the system." ir/reset)
