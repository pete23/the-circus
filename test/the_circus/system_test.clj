(ns the-circus.system-test
  (:require [clojure.test :refer [deftest is]]
            [the-circus.system :as system]
            [the-circus.xtdb :as xtdb]))

(deftest starts-and-stops
  (let [sys (system/start (system/config {:the-circus.xtdb/node {:dir nil}
                                          :the-circus.http/server {:port 0}}))]
    (try
      (is (= [{:one 1}] (xtdb/q (:the-circus.xtdb/node sys) "SELECT 1 AS one")))
      (finally (system/stop sys)))))
