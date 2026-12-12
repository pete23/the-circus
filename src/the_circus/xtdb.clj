(ns the-circus.xtdb
  "The XTDB node, and thin functions over it. Nothing smart lives here."
  (:require [clojure.string :as str]
            [integrant.core :as ig]
            [xtdb.api :as xt]
            [xtdb.node :as xtn])
  (:import [java.nio.file Path]
           [xtdb.api Xtdb$Config]))

(defn- config
  "Returns an XTDB node config. `dir` nil means in-memory.

  The Flight SQL and Postgres wire servers are always off: agents reach data only
  through our API (ADR 0012)."
  ^Xtdb$Config [{:keys [dir]}]
  (doto ^Xtdb$Config (xtn/->config
                      (cond-> {:server nil}
                        dir (assoc :log [:local {:path (str (Path/of dir (into-array String ["log"])))}]
                                   :storage [:local {:path (str (Path/of dir (into-array String
                                                                                         ["objects"])))}])))
    (.setFlightSql nil)
    (.setServer nil)))

(defn- caught-up?
  [node]
  (let [{:keys [latest-submitted-msg-ids latest-processed-msg-ids]} (xt/status node)]
    (every? (fn [[db submitted]]
              (>= (or (last (get latest-processed-msg-ids db)) -1)
                  (or (last submitted) -1)))
            latest-submitted-msg-ids)))

(defn start
  "Starts an XTDB node and waits until it has replayed its log, so the first query sees
  everything already written. Returns the node, which must be closed."
  [opts]
  (let [node (xtn/start-node (config opts))]
    (while (not (caught-up? node))
      (Thread/sleep 10))
    node))

(defn q
  "Runs `query` (SQL string, or `[sql & args]`) against `node`. Returns a vector of rows."
  ([node query] (xt/q node query))
  ([node query opts] (xt/q node query opts)))

(defn- table-not-found?
  [e]
  (some #(= "xtdb.sql.BaseTableNotFound" (.getName (class %))) (:errors (ex-data e))))

(defn q-table
  "Runs `sql` with `{table}` replaced by `table`'s SQL name, and `args`. A table that has
  never been written to does not exist in XTDB; here it reads as empty."
  [node table sql & args]
  (try
    (xt/q node (into [(str/replace sql "{table}" (name table))] args))
    (catch Exception e
      (if (table-not-found? e) [] (throw e)))))

(defn execute-tx
  "Submits `tx-ops` to `node` with transaction `metadata` (provenance, ADR 0024) and waits
  for them to be indexed. Returns the tx key. A failed transaction (e.g. an `ASSERT`)
  throws."
  ([node tx-ops] (xt/execute-tx node tx-ops))
  ([node tx-ops metadata] (xt/execute-tx node tx-ops {:metadata metadata})))

(defmethod ig/init-key ::node [_ opts]
  (start opts))

(defmethod ig/halt-key! ::node [_ ^java.lang.AutoCloseable node]
  (.close node))
