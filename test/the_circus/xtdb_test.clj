(ns the-circus.xtdb-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [the-circus.xtdb :as xtdb])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest in-memory-round-trip
  (with-open [node (xtdb/start {})]
    (xtdb/execute-tx node [[:put-docs :thing {:xt/id 1 :thing/colour "red"}]])
    (is (= [{:xt/id 1 :thing/colour "red"}] (xtdb/q node "SELECT * FROM thing")))))

(deftest no-network-servers
  (with-open [^xtdb.api.Xtdb node (xtdb/start {})]
    (is (= -1 (.getServerPort node)) "Postgres wire protocol is off (ADR 0012)")
    (is (= -1 (.getFlightSqlPort node)) "Flight SQL is off (ADR 0012)")))

(deftest survives-restart-on-disk
  (let [dir (str (Files/createTempDirectory "circus" (make-array FileAttribute 0)))]
    (try
      (with-open [node (xtdb/start {:dir dir})]
        (xtdb/execute-tx node [[:put-docs :thing {:xt/id 1}]]))
      (with-open [node (xtdb/start {:dir dir})]
        (is (= [{:xt/id 1}] (xtdb/q node "SELECT * FROM thing"))))
      (finally
        (doseq [f (reverse (file-seq (io/file dir)))] (io/delete-file f true))))))
