(ns the-circus.writer
  "The single writer (ADR 0007). Every write, to data or to definitions, goes through
  `write-batch!`, one batch at a time: validate each operation against the database as
  the batch has changed it so far, check uniqueness and references, then commit every
  row in one transaction with provenance (ADR 0017). A single write is a batch of one."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [integrant.core :as ig]
            [the-circus.classify :as classify]
            [the-circus.compile :as compile]
            [the-circus.guard :as guard]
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

;; A batch's view of the database: committed rows, overlaid by the rows the batch has
;; produced so far. `ctx` is `{:node :registry-view :pending :temps}`; `:registry-view`
;; is a private registry atom that follows definitions staged by the batch.

(defn- pending-rows
  [ctx table]
  (let [{:keys [order rows]} @(:pending ctx)]
    (for [k order :when (= table (first k))] (get rows k))))

(defn- pending?
  [ctx table id]
  (contains? (:rows @(:pending ctx)) [table id]))

(defn- view-rows
  "Current rows of `compiled`'s type matching the equality `where` map."
  [ctx {:keys [table] :as compiled} where]
  (concat (remove #(pending? ctx table (:xt/id %)) (resolve/rows (:node ctx) compiled where {}))
          (filter #(= where (select-keys % (keys where))) (pending-rows ctx table))))

(defn- view-entity
  [ctx compiled id]
  (some->> (first (view-rows ctx compiled {:xt/id id})) (ops/->entity compiled)))

(defn- view-id
  "Resolves a path segment: a temporary ID from earlier in the batch, a UUID, or a path
  key value (ADR 0022)."
  [ctx {:keys [definition] :as compiled} segment]
  (or (get @(:temps ctx) segment)
      (parse-uuid (str segment))
      (when-let [path-key (:path-key definition)]
        (:xt/id (first (view-rows ctx compiled {path-key segment}))))
      (fail ::resolve/not-found (str "nothing at " segment))))

(defn- stage!
  "Adds `row` to the batch. An entity may appear only once in a batch, so each version
  in the history is one operation (ADR 0024)."
  [ctx table row]
  (let [k [table (:xt/id row)]]
    (when (contains? (:rows @(:pending ctx)) k)
      (fail ::ops/invalid "an entity may appear only once in a batch" {:id (:xt/id row)}))
    (vswap! (:pending ctx) #(-> % (update :order conj k) (assoc-in [:rows k] row)))))

(defn- refresh-registry!
  "After a definition is staged, later operations see it."
  [ctx]
  (let [{:keys [entity-rows machine-rows]} (registry/definition-rows (:node ctx))
        overlay (fn [rows table]
                  (vals (merge (into {} (for [r rows] [(:xt/id r) r]))
                               (into {} (for [r (pending-rows ctx table)] [(:xt/id r) r])))))]
    (reset! (:registry-view ctx)
            @(registry/speculative
              {:entity-rows (overlay entity-rows (registry/table registry/entity-type-id))
               :machine-rows (overlay machine-rows (registry/table registry/machine-type-id))}))))

(defn- reg [ctx] (:registry-view ctx))

(defn- definition-problems
  "Integrity problems of a definition being written as an `entity` or `machine` row.
  `batch-types` are the names of types the batch creates: a definition may refer to one
  created later in the same batch, so mutually referencing types can be created together."
  [registry batch-types type-name {:keys [name definition]}]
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
                                              {:types (into (registry/type-names registry) batch-types)
                                               :machine-definitions (registry/machine-definitions registry)
                                               :machines (registry/active-machine-names registry)}))
     "machine" (mm/machine-definition-problems definition)
     nil)))

(defn- check-definition!
  [ctx {:keys [name builtin?]} op transition entity breaking?]
  (when builtin?
    (case op
      (:create :update) (when-let [problems (seq (definition-problems (reg ctx) (:batch-types ctx)
                                                   name entity))]
                          (fail ::ops/invalid "the definition is not sound" {:problems (vec problems)}))
      :transition (when (and (= :retire transition) (not breaking?))
                    (fail ::breaking-not-acknowledged
                          (str "retiring is a breaking change: "
                               "send a reason and Circus-Breaking: acknowledged"))))))

(defn- check-unique!
  [ctx {:keys [definition table] :as compiled} id doc]
  (when-let [path-key (:path-key definition)]
    (when (some-> (get doc path-key) str parse-uuid)
      (fail ::ops/invalid (str (name path-key) " is the path key, so it may not look like a UUID")
            {:field path-key})))
  (doseq [ks (:unique definition)
          :let [values (map doc ks)]
          :when (every? some? values)]
    ;; Unique at any instant of valid time: check current and future rows (ADR 0013).
    (let [committed (->> (apply xtdb/q-table (:node ctx) table
                                (str "SELECT _id FROM {table} FOR VALID_TIME FROM ? TO NULL WHERE "
                                     (str/join " AND " (map #(str (resolve/column %) " = ?") ks)))
                                (Instant/now) values)
                         (map :xt/id)
                         (remove #(pending? ctx table %)))
          staged (for [row (pending-rows ctx table)
                       :when (= values (map (:entity (ops/->entity compiled row)) ks))]
                   (:xt/id row))]
      (when (seq (remove #{id} (concat committed staged)))
        (fail ::conflict (str "another entity already has this " (str/join ", " (map name ks)))
              {:fields (vec ks)})))))

(defn- check-references!
  [ctx {:keys [definition]} doc]
  (doseq [[k {:keys [type]}] (:references definition)
          :let [target-id (get doc k)]
          :when target-id]
    (when-not (view-entity ctx (registry/compiled-type (reg ctx) type) target-id)
      (fail ::ops/invalid (str (name k) " refers to a " type " that does not exist") {:field k}))))

(defn- check-guards!
  "A transition happens only if its machine's guard holds for the instance, and its
  attachment's guard holds for the whole entity (ADR 0025). Both see the entity as it is
  before the transition."
  [ctx compiled id current field transition]
  (let [machine-guard (get-in compiled [:machines field :transitions transition :guard])
        attachment-guard (get-in compiled [:definition :machines field :guards transition])
        children (fn [type via]
                   (when-let [c (registry/compiled-type (reg ctx) type)]
                     (for [row (view-rows ctx c {via id})] (:entity (ops/->entity c row)))))
        refuse #(fail ::guard-failed (str (name field) "/" (name transition) ": " %)
                      {:field field :transition transition})]
    (when (and machine-guard (not (guard/holds? machine-guard (get current field) (constantly []))))
      (refuse "the machine's guard does not hold"))
    (when (and attachment-guard (not (guard/holds? attachment-guard current children)))
      (refuse "the attachment's guard does not hold"))))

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
  [ctx pairs]
  (vec (for [[old new] pairs
             row (view-rows ctx old {})
             :let [{:keys [id entity]} (ops/->entity old row)
                   migrated (ops/materialise old new entity)]
             :when (not= migrated entity)]
         (do (when-let [problems (compile/problems new migrated)]
               (fail ::ops/invalid "an additive change left an entity invalid" {:id id :problems problems}))
             [(:table new) (ops/->row new id migrated :migrate nil)]))))

(defn- definition-change
  "For an update to a definition: refuses a breaking change (ADR 0005), and returns the
  findings and the migration rows of an additive one."
  [ctx type-name current entity]
  (let [{:keys [findings pairs]} (affected-types (reg ctx) type-name current entity)]
    (when (classify/breaking? findings)
      (fail ::breaking-change
            "this change is breaking: send it to the breaking-changes endpoint"
            {:changes (vec findings)}))
    {:changes (vec findings) :rows (migration-rows ctx pairs)}))

(defn- next-entity
  [compiled current {:keys [op field transition body]}]
  (case op
    :create (ops/create compiled body)
    :update (ops/update-entity compiled current body)
    :transition (ops/transition compiled current field transition body)
    (fail ::ops/invalid (str "unknown op " op))))

(defn- with-temps
  "`request` with every string naming a temporary ID (`\"$c1\"`) replaced by its UUID."
  [ctx request]
  (let [temps @(:temps ctx)]
    (walk/postwalk #(if (and (string? %) (contains? temps %)) (get temps %) %) request)))

(defn- apply-op!
  "Validates one operation against the batch's view and stages its rows. Returns its
  result."
  [ctx breaking? request]
  (let [{:keys [type op id transition] :as request} (with-temps ctx request)
        compiled (or (registry/compiled-type (reg ctx) type)
                     (fail ::resolve/not-found (str "no entity type " type)))
        _ (when (= "retired" (:state compiled))
            (fail ::frozen (str type " is retired")))
        id (if (= :create op) (uuid-v7) (view-id ctx compiled id))
        _ (when-let [temp (:$id request)] (vswap! (:temps ctx) assoc (str "$" temp) id))
        current (when-not (= :create op)
                  (or (:entity (view-entity ctx compiled id))
                      (fail ::resolve/not-found (str "no " type " " id))))
        _ (when (and (:builtin? compiled)
                     (= "retired" (get-in current [:status :state]))
                     (not= :revive transition))
            (fail ::frozen "a retired definition can only be revived"))
        _ (when (= :transition op)
            (check-guards! ctx compiled id current (:field request) transition))
        entity (next-entity compiled current request)]
    (check-definition! ctx compiled op transition entity breaking?)
    (check-unique! ctx compiled id entity)
    (check-references! ctx compiled entity)
    (let [{:keys [changes rows]} (when (and (:builtin? compiled) (= :update op))
                                   (definition-change ctx type current entity))]
      (stage! ctx (:table compiled)
              (ops/->row compiled id entity op (when transition
                                                 (str (name (:field request)) "/" (name transition)))))
      (doseq [[table row] rows] (stage! ctx table row))
      (when (:builtin? compiled) (refresh-registry! ctx))
      (cond-> {:id id :entity entity}
        changes (assoc :changes changes :migrated (count rows))))))

(defn- write-locked
  [{:keys [node registry]} {:keys [ops dry-run? provenance breaking?]}]
  (let [ctx {:node node
             ;; A private copy: definitions staged by this batch are visible to its later
             ;; operations, and to nothing else until commit.
             :registry-view (atom @registry)
             :pending (volatile! {:order [] :rows {}})
             :temps (volatile! {})
             :batch-types (set (for [{:keys [type op body]} ops
                                     :when (and (= "entity" type) (= :create op))]
                                 (:name body)))}
        results (mapv #(apply-op! ctx breaking? %) ops)
        {:keys [order rows]} @(:pending ctx)]
    (if dry-run?
      (mapv #(assoc % :dry-run true) results)
      (let [tx (xtdb/execute-tx node
                                (for [[table :as k] order] [:put-docs table (get rows k)])
                                (into {} (remove (comp nil? val)) provenance))]
        (when (some #(#{(registry/table registry/entity-type-id) (registry/table registry/machine-type-id)}
                      (first %))
                    order)
          (registry/reload! registry node))
        (mapv #(assoc % :tx-id (:tx-id tx)) results)))))

(defn write-batch!
  "Performs a batch: `{:ops [request ..] :dry-run? :provenance :breaking?}`. Each request
  is `{:type :op :id :field :transition :body}`, with `:op` one of `:create`, `:update`,
  `:transition`, and `:id` a path segment or an earlier temporary ID. A create may
  declare `:$id`, after which `\"$name\"` anywhere in later requests means its UUID.
  `:provenance` is `{:actor :request-id :reason}`. All or nothing: returns a vector of
  `{:id :entity :tx-id}` (or `:dry-run true`), or throws `ex-info` with a namespaced
  `:type` and writes nothing."
  [{:keys [lock] :as writer} batch]
  (locking lock
    (write-locked writer batch)))

(defn write!
  "Performs one write, as a batch of one. See `write-batch!`."
  [writer request]
  (first (write-batch! writer (assoc (select-keys request [:dry-run? :provenance :breaking?])
                                     :ops [(dissoc request :dry-run? :provenance :breaking?)]))))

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
