(ns the-circus.resolve
  "Reading entities, and turning a path segment into an ID: a UUID, or a value of the
  type's path key (ADR 0022).

  A type with sensitive attributes keeps them in a second table, its vault, keyed by the
  same ID and written in the same transaction at the same valid time (ADR 0019). Every
  read here joins the two, so nothing else needs to know; once a vault record is erased,
  reads simply lack those attributes."
  (:require [clojure.string :as str]
            [the-circus.ops :as ops]
            [the-circus.xtdb :as xtdb]))

(defn column
  "The SQL name of a stored keyword: `:submitted-at` is `submitted_at`, `:status/state`
  is `status$state`, and `:xt/id` is `_id`."
  [k]
  (let [snake #(str/replace % "-" "_")]
    (cond
      (= :xt/id k) "_id"
      (namespace k) (str (snake (namespace k)) "$" (snake (name k)))
      :else (snake (name k)))))

(def reserved-segments
  "Path segments under `/e/{type}/` that are routes, so may not be path key values."
  #{"history" "non-conforming"})

(defn- temporal
  "SQL and arguments for a read: as of `valid-at`, current and future from `from`, every
  version with `all?`, or current."
  [{:keys [valid-at from all?]}]
  (cond
    all? [" FOR ALL VALID_TIME" []]
    valid-at [" FOR VALID_TIME AS OF ?" [valid-at]]
    from [" FOR VALID_TIME FROM ? TO NULL" [from]]
    :else ["" []]))

(defn- condition
  "SQL and arguments for one `where` entry. A set value means any of its members."
  [[k v]]
  (if (set? v)
    [(str (column k) " IN (" (str/join ", " (repeat (count v) "?")) ")") (seq v)]
    [(str (column k) " = ?") [v]]))

(defn- select
  [node table where opts]
  (let [[tsql targs] (temporal opts)
        conditions (map condition where)
        extra (when-let [w (:sql opts)] [w])]
    (apply xtdb/q-table node table
           (str "SELECT *" (when (:all? opts) ", _valid_from, _valid_to") " FROM {table}" tsql
                (when (or (seq conditions) extra)
                  (str " WHERE " (str/join " AND " (concat (map first conditions) extra))))
                (when (:all? opts) " ORDER BY _valid_from"))
           (concat targs (mapcat second conditions) (:args opts)))))

(defn- vault-key
  "Joins a main row to its vault row: by ID, and for versions by valid-from too, since
  both halves of a version are written together."
  [opts row]
  (if (:all? opts) [(:xt/id row) (:xt/valid-from row)] (:xt/id row)))

(defn rows
  "Rows of `compiled`'s type matching the equality `where` map (stored keys to values; a
  set value matches any member), with their vault rows joined. `opts` chooses the time:
  `:valid-at`, `:from` (current and future), `:all?` (every version, with valid period,
  oldest first), or current. `:sql` and `:args` add a raw condition on the main table."
  [node {:keys [table vault sensitive]} where opts]
  (if (empty? sensitive)
    (select node table where opts)
    (let [vault-where (select-keys where sensitive)
          main-where (apply dissoc where sensitive)
          ids (when (seq vault-where)
                (set (map :xt/id (select node vault vault-where opts))))
          main (when-not (and ids (empty? ids))
                 (select node table (cond-> main-where ids (assoc :xt/id ids)) opts))
          halves (when (seq main)
                   (into {} (for [v (select node vault {:xt/id (set (map :xt/id main))}
                                            (dissoc opts :sql :args))]
                              [(vault-key opts v) (dissoc v :xt/id :xt/valid-from :xt/valid-to)])))]
      (for [row main] (merge row (get halves (vault-key opts row)))))))

(defn split-row
  "Splits a full stored row into `[main vault]`: sensitive attributes go to the vault, if
  the type has any. An erased entity has no vault."
  [{:keys [sensitive]} row]
  (if (empty? sensitive)
    [row nil]
    [(apply dissoc row sensitive)
     (when-not (get row (keyword ops/system-namespace "erased"))
       (assoc (select-keys row sensitive) :xt/id (:xt/id row)))]))

(defn entity
  "The current entity with `id`, as `ops/->entity` returns it, or nil."
  [node compiled id opts]
  (some->> (first (rows node compiled {:xt/id id} opts))
           (ops/->entity compiled)))

(defn id
  "Resolves path `segment` to an entity ID. A UUID-shaped segment is an ID; anything else
  is a value of the type's path key, resolved as of `valid-at` if given. Throws
  `::not-found`."
  [node {:keys [definition] :as compiled} segment opts]
  (or (parse-uuid segment)
      (when-let [path-key (:path-key definition)]
        (:xt/id (first (rows node compiled {path-key segment} opts))))
      (throw (ex-info (str "nothing at " segment) {:type ::not-found}))))
