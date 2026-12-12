(ns the-circus.registry
  "Compiled definitions, by name. A projection of the `entity` and `machine` tables,
  reloaded synchronously by the writer after every write to either (ADR 0021, 0025)."
  (:require [clojure.string :as str]
            [integrant.core :as ig]
            [the-circus.compile :as compile]
            [the-circus.metamodel :as mm]
            [the-circus.xtdb :as xtdb]))

(def entity-type-id
  "Stable ID of the built-in `entity` type."
  #uuid "00000000-0000-7000-8000-000000000001")

(def machine-type-id
  "Stable ID of the built-in `machine` type."
  #uuid "00000000-0000-7000-8000-000000000002")

(def active-retired-id
  "Stable ID of the built-in `active-retired` machine."
  #uuid "00000000-0000-7000-8000-000000000003")

(defn table
  "The XTDB table holding entities of the type with `type-id`. Keyed by the stable ID,
  not the name, so a type can be renamed without moving data (ADR 0010)."
  [type-id]
  (keyword (str "t_" (str/replace (str type-id) "-" ""))))

(defn vault
  "The XTDB table holding the sensitive attributes of entities of the type with
  `type-id`, erasable without touching the rest of their history (ADR 0019)."
  [type-id]
  (keyword (str "v_" (str/replace (str type-id) "-" ""))))

(def builtin-type-ids
  "Name → stable ID of the built-in types."
  {"entity" entity-type-id "machine" machine-type-id})

(defn- machine-rows
  [node]
  (xtdb/q-table node (table machine-type-id) "SELECT * FROM {table}"))

(defn- entity-rows
  [node]
  (xtdb/q-table node (table entity-type-id) "SELECT * FROM {table}"))

(defn- state
  "Registry state from the rows of the `entity` and `machine` tables."
  [entity-rows machine-rows]
  (let [machines (into {"active-retired" {:id active-retired-id
                                          :definition mm/active-retired
                                          :state "active"}}
                       (for [{:keys [xt/id name definition] :as row} machine-rows]
                         [name {:id id :definition definition :state (:status/state row)}]))
        machine-defs (update-vals machines :definition)
        compile-type (fn [id name definition state]
                       (assoc (compile/compile-type definition machine-defs)
                              :id id :name name :table (table id) :vault (vault id) :state state
                              :builtin? (contains? builtin-type-ids name)))
        builtins (for [[name id] builtin-type-ids]
                   [name (compile-type id name (get-in mm/bootstrap [:types name]) "active")])
        types (into {}
                    (concat (for [{:keys [xt/id name definition] :as row} entity-rows
                                  :when (not (contains? builtin-type-ids name))]
                              [name (compile-type id name definition (:status/state row))])
                            builtins))]
    {:machines machines :types types}))

(defn reload!
  "Reloads every definition from `node`. Returns the new state."
  [registry node]
  (reset! registry (state (entity-rows node) (machine-rows node))))

(defn definition-rows
  "Current rows of the `entity` and `machine` tables in `node`, as
  `{:entity-rows :machine-rows}`."
  [node]
  {:entity-rows (entity-rows node) :machine-rows (machine-rows node)})

(defn speculative
  "A registry as it would be with these definition rows: for checking later operations
  of a batch against definitions created or changed earlier in it (ADR 0017)."
  [{:keys [entity-rows machine-rows]}]
  (atom (state entity-rows machine-rows)))

(defn compiled-type
  "The compiled type called `type-name`, or nil."
  [registry type-name]
  (get-in @registry [:types type-name]))

(defn machine-definitions
  "Name → definition of every named machine."
  [registry]
  (update-vals (:machines @registry) :definition))

(defn compiled-types
  "Every compiled type."
  [registry]
  (vals (:types @registry)))

(defn type-names
  "Names of every type, built-in included."
  [registry]
  (set (keys (:types @registry))))

(defn active-machine-names
  "Names of every machine that may be attached: those not retired."
  [registry]
  (set (for [[name {:keys [state]}] (:machines @registry) :when (= "active" state)] name)))

(defmethod ig/init-key ::registry [_ {:keys [node]}]
  (doto (atom nil) (reload! node)))
