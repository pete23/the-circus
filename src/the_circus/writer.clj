(ns the-circus.writer
  "The single writer (ADR 0007). Every write, to data or to definitions, goes through
  `write!`, one at a time: validate, check uniqueness and references, submit with
  provenance, and reload the registry if a definition changed."
  (:require [clojure.string :as str]
            [integrant.core :as ig]
            [the-circus.classify :as classify]
            [the-circus.compile :as compile]
            [the-circus.metamodel :as mm]
            [the-circus.ops :as ops]
            [the-circus.registry :as registry]
            [the-circus.resolve :as resolve]
            [the-circus.xtdb :as xtdb])
  (:import [java.security SecureRandom]
           [java.time Instant]
           [java.util UUID]))

(def ^:private random (SecureRandom.))

(defn- uuid-v7
  "A time-ordered UUID (ADR 0013)."
  []
  (let [ms (System/currentTimeMillis)
        msb (bit-or (bit-shift-left ms 16) 0x7000 (bit-and (.nextLong random) 0xfff))
        lsb (bit-or (bit-and (.nextLong random) 0x3fffffffffffffff) Long/MIN_VALUE)]
    (UUID. msb lsb)))

(defn- fail
  [type message & [data]]
  (throw (ex-info message (assoc data :type type))))

(defn- definition-problems
  "Integrity problems of a definition being written as an `entity` or `machine` row."
  [registry type-name {:keys [name definition]}]
  (concat
   (when (not= name (:name definition))
     [{:path [:name] :message "must equal the definition's name"}])
   (case type-name
     "entity" (concat
               (when (contains? (set (concat (keys (:attributes definition))
                                             (keys (:references definition))
                                             (keys (:machines definition))))
                                (keyword ops/system-namespace))
                 [{:path [:circus] :message "the field name circus is reserved (ADR 0024)"}])
               (mm/entity-definition-problems definition
                                              {:types (registry/type-names registry)
                                               :machines (registry/active-machine-names registry)}))
     "machine" (mm/machine-definition-problems definition)
     nil)))

(defn- check-definition!
  [registry {:keys [name builtin?]} op transition entity breaking?]
  (when builtin?
    (case op
      (:create :update) (when-let [problems (seq (definition-problems registry name entity))]
                          (fail ::ops/invalid "the definition is not sound" {:problems (vec problems)}))
      :transition (when (and (= :retire transition) (not breaking?))
                    (fail ::breaking-not-acknowledged
                          (str "retiring is a breaking change: "
                               "send a reason and Circus-Breaking: acknowledged"))))))

(defn- check-unique!
  [node {:keys [definition table]} id doc]
  (when-let [path-key (:path-key definition)]
    (when (some-> (get doc path-key) str parse-uuid)
      (fail ::ops/invalid (str (name path-key) " is the path key, so it may not look like a UUID")
            {:field path-key})))
  (doseq [ks (:unique definition)
          :let [values (map doc ks)]
          :when (every? some? values)]
    ;; Unique at any instant of valid time: check current and future rows (ADR 0013).
    (when (seq (apply xtdb/q-table node table
                      (str "SELECT _id FROM {table} FOR VALID_TIME FROM ? TO NULL WHERE _id <> ? AND "
                           (str/join " AND " (map #(str (resolve/column %) " = ?") ks)))
                      (Instant/now) id values))
      (fail ::conflict (str "another entity already has this " (str/join ", " (map name ks)))
            {:fields (vec ks)}))))

(defn- check-references!
  [node registry {:keys [definition]} doc]
  (doseq [[k {:keys [type]}] (:references definition)
          :let [target-id (get doc k)]
          :when target-id]
    (when-not (resolve/entity node (registry/compiled-type registry type) target-id {})
      (fail ::ops/invalid (str (name k) " refers to a " type " that does not exist") {:field k}))))

(defn- recompile
  "`compiled` with a new `definition`, against `machine-defs`, keeping its identity."
  [compiled definition machine-defs]
  (merge (compile/compile-type definition machine-defs)
         (select-keys compiled [:id :name :table :state :builtin?])))

(defn- affected-types
  "For an update to the definition row `current` of built-in type `type-name`, becoming
  `entity`: the findings, and `[old new]` compiled pairs for every type whose entities
  the change reaches."
  [registry type-name current entity]
  (let [machine-defs (registry/machine-definitions registry)
        old-def (:definition current)
        new-def (:definition entity)]
    (when (or (contains? registry/builtin-type-ids (:name current)) (= "active-retired" (:name current)))
      (fail ::ops/invalid "built-in definitions change only with a platform upgrade"))
    (case type-name
      "entity"
      (let [old (registry/compiled-type registry (:name current))]
        {:findings (classify/entity-type old-def new-def machine-defs)
         :pairs [[old (recompile old new-def machine-defs)]]})

      "machine"
      (let [machine-defs (assoc machine-defs (:name current) new-def)]
        {:findings (classify/machine [] old-def new-def)
         :pairs (for [c (registry/compiled-types registry)
                      :when (some #(= (:name current) (:use %)) (vals (get-in c [:definition :machines])))]
                  [c (recompile c (:definition c) machine-defs)])}))))

(defn- migration-rows
  "Rows to write so every current entity of each `[old new]` pair conforms to `new`.
  Entities the change does not touch are not rewritten (ADR 0024)."
  [node pairs]
  (for [[old new] pairs
        row (resolve/rows node old {} {})
        :let [{:keys [id entity]} (ops/->entity old row)
              migrated (ops/materialise old new entity)]
        :when (not= migrated entity)]
    (do (when-let [problems (compile/problems new migrated)]
          (fail ::ops/invalid "an additive change left an entity invalid" {:id id :problems problems}))
        [(:table new) (ops/->row new id migrated :migrate nil)])))

(defn- definition-change
  "For an update to a definition: refuses a breaking change (ADR 0005), and returns the
  findings and the migration rows of an additive one."
  [node registry type-name current entity]
  (let [{:keys [findings pairs]} (affected-types registry type-name current entity)]
    (when (classify/breaking? findings)
      (fail ::breaking-change
            "this change is breaking: send it to the breaking-changes endpoint"
            {:changes (vec findings)}))
    {:changes (vec findings) :rows (vec (migration-rows node pairs))}))

(defn- next-entity
  [compiled current {:keys [op field transition body]}]
  (case op
    :create (ops/create compiled body)
    :update (ops/update-entity compiled current body)
    :transition (ops/transition compiled current field transition body)))

(defn- write-locked
  [{:keys [node registry]} {:keys [type op id transition dry-run? provenance breaking?] :as request}]
  (let [compiled (or (registry/compiled-type registry type)
                     (fail ::resolve/not-found (str "no entity type " type)))
        _ (when (= "retired" (:state compiled))
            (fail ::frozen (str type " is retired")))
        id (if (= :create op) (uuid-v7) (resolve/id node compiled id {}))
        current (when-not (= :create op)
                  (or (:entity (resolve/entity node compiled id {}))
                      (fail ::resolve/not-found (str "no " type " " id))))
        _ (when (and (:builtin? compiled)
                     (= "retired" (get-in current [:status :state]))
                     (not= :revive transition))
            (fail ::frozen "a retired definition can only be revived"))
        entity (next-entity compiled current request)]
    (check-definition! registry compiled op transition entity breaking?)
    (check-unique! node compiled id entity)
    (check-references! node registry compiled entity)
    (let [{:keys [changes rows]} (when (and (:builtin? compiled) (= :update op))
                                   (definition-change node registry type current entity))
          result (cond-> {:id id :entity entity}
                   changes (assoc :changes changes :migrated (count rows)))]
      (if dry-run?
        (assoc result :dry-run true)
        (let [row (ops/->row compiled id entity op (when transition
                                                     (str (name (:field request)) "/" (name transition))))
              ;; The definition and every entity it migrates commit together.
              tx (xtdb/execute-tx node
                                  (into [[:put-docs (:table compiled) row]]
                                        (for [[table r] rows] [:put-docs table r]))
                                  (into {} (remove (comp nil? val)) provenance))]
          (when (:builtin? compiled)
            (registry/reload! registry node))
          (assoc result :tx-id (:tx-id tx)))))))

(defn write!
  "Performs one write. `request` is `{:type :op :id :field :transition :body :dry-run?
  :provenance :breaking?}`, where `:op` is `:create`, `:update` or `:transition`, `:id` is
  a path segment, and `:provenance` is `{:actor :request-id :reason}`. Returns
  `{:id :entity :tx-id}`, or `{:id :entity :dry-run true}`. Throws `ex-info` with a
  namespaced `:type`."
  [{:keys [lock] :as writer} request]
  (locking lock
    (write-locked writer request)))

(defn- bootstrap!
  "Writes the built-in definitions as rows of their own types, once. They go through the
  same `ops` as any other definition, so `/m/entity` reads like any type (ADR 0021)."
  [node registry]
  (let [entity-type (registry/compiled-type registry "entity")
        machine-type (registry/compiled-type registry "machine")]
    (when-not (resolve/entity node entity-type registry/entity-type-id {})
      (xtdb/execute-tx
       node
       (concat
        (for [[name id] registry/builtin-type-ids]
          [:put-docs (:table entity-type)
           (ops/->row entity-type id
                      (ops/create entity-type {:name name :definition (get-in mm/bootstrap [:types name])})
                      :create nil)])
        [[:put-docs (:table machine-type)
          (ops/->row machine-type registry/active-retired-id
                     (ops/create machine-type {:name "active-retired" :definition mm/active-retired})
                     :create nil)]])
       {:actor "the-circus" :reason "bootstrap"})
      (registry/reload! registry node))))

(defmethod ig/init-key ::writer [_ {:keys [node registry]}]
  (bootstrap! node registry)
  {:node node :registry registry :lock (Object.)})
