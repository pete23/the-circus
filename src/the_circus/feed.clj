(ns the-circus.feed
  "History, read from the XTDB transaction history (ADR 0015). Nothing here is written;
  every change is rendered from the version it produced and its transaction's
  provenance (ADR 0024)."
  (:require [the-circus.ops :as ops]
            [the-circus.xtdb :as xtdb])
  (:import [java.time ZonedDateTime]))

(defn- instant [^ZonedDateTime t] (some-> t .toInstant))

(defn- transactions
  "Committed transactions by system time, with their provenance."
  [node]
  (into {}
        (for [{:keys [xt/id system-time user-metadata]}
              (xtdb/q node "SELECT _id, system_time, user_metadata FROM xt.txs WHERE committed")]
          [(instant system-time) {:tx-id id :provenance user-metadata}])))

(defn entity-history
  "Every version of entity `id`, oldest first, each with its valid period, operation,
  transition, transaction ID and provenance."
  [node {:keys [table] :as compiled} id]
  (let [txs (transactions node)]
    (for [row (xtdb/q-table node table
                            (str "SELECT *, _valid_from, _valid_to FROM {table} FOR ALL VALID_TIME"
                                 " WHERE _id = ? ORDER BY _valid_from")
                            id)
          :let [{:keys [entity circus]} (ops/->entity compiled row)
                {:keys [valid-from valid-to op transition]} circus]]
      (merge {:valid-from valid-from
              :valid-to valid-to
              :op op
              :transition transition
              :entity entity}
             ;; A version written at "now" has valid-from equal to its transaction's
             ;; system time, which is how it finds its provenance.
             (get txs valid-from)))))
