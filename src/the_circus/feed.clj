(ns the-circus.feed
  "The history feed, read from the XTDB transaction history (ADR 0015). Nothing here is
  written; every change is rendered from the version it produced and its transaction's
  provenance (ADR 0024). Every scope returns the same change records, oldest first, and
  the cursor is the transaction ID: ask for changes `after` the last one you saw."
  (:require [clojure.string :as str]
            [the-circus.ops :as ops]
            [the-circus.xtdb :as xtdb])
  (:import [java.time ZonedDateTime]))

(def ^:private page-size
  "Transactions per page of the type and global feeds."
  100)

(defn- instant [^ZonedDateTime t] (some-> t .toInstant))

(defn- tx-entry
  [{:keys [xt/id system-time user-metadata]}]
  [(instant system-time) {:tx-id id :provenance user-metadata}])

(defn- transactions-at
  "Committed transactions at each of `instants`, by system time."
  [node instants]
  (if (empty? instants)
    {}
    (into {} (map tx-entry)
          (xtdb/q node (into [(str "SELECT _id, system_time, user_metadata FROM xt.txs WHERE committed"
                                   " AND system_time IN (" (str/join ", " (repeat (count instants) "?")) ")")]
                             instants)))))

(defn- change
  "A change record for a stored version. A version written at \"now\" has valid-from
  equal to its transaction's system time, which is how it finds its provenance."
  [{:keys [name] :as compiled} txs row]
  (let [{:keys [id entity circus]} (ops/->entity compiled row)
        {:keys [valid-from valid-to op transition]} circus]
    (merge {:type name :id id :valid-from valid-from :valid-to valid-to
            :op op :transition transition :entity entity}
           (get txs valid-from))))

(defn- versions
  [node {:keys [table]} where & args]
  (apply xtdb/q-table node table
         (str "SELECT *, _valid_from, _valid_to FROM {table} FOR ALL VALID_TIME WHERE " where
              " ORDER BY _valid_from")
         args))

(defn entity-history
  "Every version of entity `id`, oldest first, after transaction `after` if given."
  [node compiled id {:keys [after]}]
  (let [rows (versions node compiled "_id = ?" id)
        txs (transactions-at node (distinct (map (comp instant :xt/valid-from) rows)))]
    (cond->> (map #(change compiled txs %) rows)
      after (filter #(> (or (:tx-id %) -1) after)))))

(defn changes
  "Changes to entities of `compiled-types` in the next page of transactions after
  `after` (all of them if nil), oldest first. Each page holds whole transactions.
  Returns `{:changes [..] :next tx-id}`; `:next` advances past the page even when a
  caller's filters leave none of its changes, and is nil when there is nothing new."
  [node compiled-types {:keys [after]}]
  (let [txs (xtdb/q node ["SELECT _id, system_time, user_metadata FROM xt.txs
                           WHERE committed AND _id > ? ORDER BY _id LIMIT ?"
                          (or after -1) page-size])]
    (when (seq txs)
      (let [by-time (into {} (map tx-entry) txs)
            from (instant (:system-time (first txs)))
            to (instant (:system-time (last txs)))]
        {:changes (->> (for [compiled compiled-types
                             row (versions node compiled "_valid_from >= ? AND _valid_from <= ?" from to)]
                         (change compiled by-time row))
                       (sort-by (juxt :tx-id :type #(str (:id %))))
                       vec)
         :next (:xt/id (last txs))}))))

(defn matches?
  "True if `change` passes the filters: `:ops` and `:transitions` are sets of strings,
  `:transition-names` a set of bare transition names whose field must be in
  `:fields-by-type` (type name → set of field names, for a machine filter)."
  [{:keys [ops transitions transition-names fields-by-type]} {:keys [type op transition]}]
  (let [[field tname] (some-> transition (str/split #"/" 2))]
    (and (or (empty? ops) (contains? ops op))
         (or (empty? transitions) (contains? transitions transition))
         (or (nil? fields-by-type)
             (and field (contains? (get fields-by-type type) field)
                  (or (empty? transition-names) (contains? transition-names tname)))))))
