(ns the-circus.resolve
  "Reading current entities, and turning a path segment into an ID: a UUID, or a value of
  the type's path key (ADR 0022)."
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

(defn- valid-time-clause
  [valid-at]
  (if valid-at " FOR VALID_TIME AS OF ?" ""))

(defn rows
  "Current rows of `compiled`'s type matching the equality `where` map (stored keys to
  values), as of `valid-at` if given."
  [node {:keys [table]} where {:keys [valid-at]}]
  (let [conditions (for [k (keys where)] (str (column k) " = ?"))]
    (apply xtdb/q-table node table
           (str "SELECT * FROM {table}" (valid-time-clause valid-at)
                (when (seq conditions) (str " WHERE " (str/join " AND " conditions))))
           (concat (when valid-at [valid-at]) (vals where)))))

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
