(ns the-circus.metamodel
  "What a definition is. The Malli schema of entity type and state machine definitions,
  the integrity rules a whole definition must satisfy, and the fixed bootstrap
  definitions that the platform itself runs on (ADR 0021, 0025).

  Definitions are EDN here: keyword keys for names (attributes, fields, transitions),
  strings for values (type names, machine names, states)."
  (:require [clojure.set :as set]
            [malli.core :as m]
            [malli.error :as me]))

(def name-pattern
  "Names of types, machines, attributes, fields and transitions: lowercase kebab-case."
  #"^[a-z][a-z0-9]*(-[a-z0-9]+)*$")

(def ^:private Name [:re name-pattern])

(def ^:private Key [:and :keyword [:fn {:error/message "should be lowercase kebab-case"}
                                   #(re-matches name-pattern (name %))]])

(def attribute-types
  "The closed set of attribute types a definition may use."
  #{:string :integer :decimal :boolean :date :instant :enum :money :quantity})

(def ^:private builtin-attribute-types
  "Attribute types only the bootstrap definitions may use."
  #{:names :entity-definition :machine-definition})

(def ^:private Attribute
  [:map {:closed true}
   [:type (into [:enum] (concat attribute-types builtin-attribute-types))]
   [:required {:optional true} :boolean]
   [:default {:optional true} :any]
   [:values {:optional true} [:vector {:min 1} Name]]
   [:min {:optional true} number?]
   [:max {:optional true} number?]
   [:min-length {:optional true} nat-int?]
   [:max-length {:optional true} nat-int?]
   [:pattern {:optional true} :string]
   [:unit {:optional true} :string]
   [:sensitive {:optional true} :boolean]
   [:business-time {:optional true} :boolean]])

(def ^:private Attributes [:map-of Key Attribute])

(def ^:private Reference
  [:map {:closed true}
   [:type Name]
   [:cardinality [:enum :one :many]]
   [:ownership [:enum :owned :associated]]
   [:required {:optional true} :boolean]])

(def ^:private Path [:vector {:min 1} Key])

(def Guard
  "A declarative predicate (ADR 0009). Paths are vectors of keys into the nested form.
  `:children` quantifies over entities of another type that are owned by this one: those
  whose reference `:via` points here with ownership `owned`."
  [:schema {:registry {::guard [:or
                                [:map {:closed true} [:all [:vector [:ref ::guard]]]]
                                [:map {:closed true} [:any [:vector [:ref ::guard]]]]
                                [:map {:closed true} [:not [:ref ::guard]]]
                                [:map {:closed true} [:eq [:tuple Path :any]]]
                                [:map {:closed true} [:present Path]]
                                [:map {:closed true}
                                 [:children [:map {:closed true}
                                             [:type Name]
                                             [:via Key]
                                             [:quantifier [:enum :any :all :none]]
                                             [:where {:optional true} [:ref ::guard]]]]]]}}
   ::guard])

(def ^:private Transition
  [:map {:closed true}
   [:from [:vector {:min 1} Name]]
   [:to Name]
   [:sets {:optional true} [:map-of Key [:map {:closed true} [:required {:optional true} :boolean]]]]
   [:guard {:optional true} Guard]])

(def ^:private machine-entries
  [[:attributes {:optional true} Attributes]
   [:initial Name]
   [:states [:vector {:min 1} Name]]
   [:terminal {:optional true} [:vector Name]]
   [:transitions [:map-of Key Transition]]])

(def MachineDefinition
  "Schema of a named state machine definition, as stored at `/s/{machine}`."
  (into [:map {:closed true} [:name Name]] machine-entries))

(def ^:private AttachmentGuards
  "Guards an attachment adds to its machine's transitions, over the whole host entity."
  [:guards {:optional true} [:map-of Key Guard]])

(def ^:private Attachment
  [:multi {:dispatch #(if (contains? % :use) :use :inline)}
   [:use [:map {:closed true} [:use Name] AttachmentGuards]]
   [:inline (into [:map {:closed true} [:inline [:= true]] AttachmentGuards] machine-entries)]])

(def EntityDefinition
  "Schema of an entity type definition, as stored at `/m/{type}`."
  [:map {:closed true}
   [:name Name]
   [:attributes {:optional true} Attributes]
   [:references {:optional true} [:map-of Key Reference]]
   [:unique {:optional true} [:vector [:vector {:min 1} Key]]]
   [:path-key {:optional true} [:maybe Key]]
   [:machines {:optional true} [:map-of Key Attachment]]])

(defn- explain
  [schema value]
  (some-> (m/explain schema value) me/humanize))

(defn- problem [path message] {:path path :message message})

(defn- builtin-type-problems
  [{:keys [attributes]} path]
  (for [[k {:keys [type]}] attributes
        :when (builtin-attribute-types type)]
    (problem (conj path :attributes k :type) (str type " is reserved for built-in definitions"))))

(defn- attribute-problems
  [attributes path]
  (concat
   (for [[k {:keys [type values]}] attributes
         :when (and (= :enum type) (empty? values))]
     (problem (conj path k :values) "an enum needs values"))
   (for [[k {:keys [type values]}] attributes
         :when (and values (not= :enum type))]
     (problem (conj path k :values) "only an enum has values"))
   (for [[k {:keys [type values] :as attr}] attributes
         :when (contains? attr :default)
         :let [d (:default attr)]
         :when (if (= :enum type)
                 (not (some #{d} values))
                 (not (m/validate (case type
                                    :string :string
                                    :integer :int
                                    :decimal number?
                                    :boolean :boolean
                                    :any)
                                  d)))]
     (problem (conj path k :default) "default does not conform to the attribute's type"))))

(defn- guard-children
  "Every `:children` clause in `guard`."
  [guard]
  (filter :children (tree-seq coll? #(if (map? %) (vals %) %) guard)))

(defn- machine-problems
  "Integrity problems within one machine, whether named or attached inline."
  [{:keys [attributes initial states terminal transitions]} path]
  (let [state-set (set states)]
    (concat
     (attribute-problems attributes (conj path :attributes))
     (for [[t {:keys [guard]}] transitions
           :when (seq (guard-children guard))]
       (problem (conj path :transitions t :guard)
                "a machine's guards see only its instance; guard on children from the attachment"))
     (when (not= (count states) (count state-set))
       [(problem (conj path :states) "states must be distinct")])
     (when-not (state-set initial)
       [(problem (conj path :initial) (str "\"" initial "\" is not a declared state"))])
     (for [s terminal :when (not (state-set s))]
       (problem (conj path :terminal) (str "\"" s "\" is not a declared state")))
     (for [[t {:keys [from to]}] transitions
           s (conj from to)
           :when (not (state-set s))]
       (problem (conj path :transitions t) (str "\"" s "\" is not a declared state")))
     (for [[t {:keys [from]}] transitions
           s from
           :when (some #{s} terminal)]
       (problem (conj path :transitions t :from) (str "\"" s "\" is terminal")))
     (for [[t {:keys [sets]}] transitions
           a (keys sets)
           :when (not (contains? attributes a))]
       (problem (conj path :transitions t :sets a) "a transition sets only its own machine's attributes")))))

(defn machine-definition-problems
  "Returns a seq of `{:path :message}` problems with a named machine definition, empty
  if it is sound. Checks shape first; integrity rules only run on a well-shaped one."
  [definition]
  (if-let [shape (explain MachineDefinition definition)]
    [(problem [] shape)]
    (concat (builtin-type-problems definition [])
            (machine-problems definition []))))

(defn entity-definition-problems
  "Returns a seq of `{:path :message}` problems with an entity type definition, empty
  if it is sound. `context` is `{:types #{names} :machines #{names}}`, the definitions it
  may refer to (the type may always refer to itself), plus `:builtin? true` for the
  bootstrap definitions, which may use reserved attribute types. Checks shape first;
  integrity rules only run on a well-shaped one."
  [definition {:keys [types machines machine-definitions builtin?] :or {types #{} machines #{}}}]
  (if-let [shape (explain EntityDefinition definition)]
    [(problem [] shape)]
    (let [{:keys [name attributes references unique path-key] attached :machines} definition
          fields (concat (keys attributes) (keys references) (keys attached))
          unique-fields (set/union (set (keys attributes)) (set (keys references)))
          types (conj types name)]
      (concat
       (when-not builtin? (builtin-type-problems definition []))
       (attribute-problems attributes [:attributes])
       (for [[f n] (frequencies fields) :when (> n 1)]
         (problem [f] "a field name is used more than once"))
       (for [[k {:keys [type]}] references
             :when (not (types type))]
         (problem [:references k :type] (str "\"" type "\" is not a known entity type")))
       (for [ks unique
             k ks
             :when (not (unique-fields k))]
         (problem [:unique] (str k " is not an attribute or reference")))
       (when (and path-key (not (some #{[path-key]} unique)))
         [(problem [:path-key] "the path key must be a single-attribute unique constraint")])
       (when (and path-key (not (contains? attributes path-key)))
         [(problem [:path-key] "the path key must be an attribute")])
       (mapcat (fn [[field attachment]]
                 (if-let [machine (:use attachment)]
                   (when-not (machines machine)
                     [(problem [:machines field :use] (str "\"" machine "\" is not a known machine"))])
                   (machine-problems attachment [:machines field])))
               attached)
       (for [[field {:keys [guards] machine :use :as attachment}] attached
             :let [transitions (:transitions (if machine (get machine-definitions machine) attachment))]
             :when (or (not machine) (contains? machine-definitions machine))
             t (keys guards)
             :when (not (contains? transitions t))]
         (problem [:machines field :guards t] "guards a transition the machine does not have"))
       (for [[field {:keys [guards]}] attached
             [t guard] guards
             {{:keys [type]} :children} (guard-children guard)
             :when (not (types type))]
         (problem [:machines field :guards t] (str "\"" type "\" is not a known entity type")))))))

(def active-retired
  "The built-in machine that freezes and thaws types and machines (ADR 0018)."
  {:name "active-retired"
   :initial "active"
   :states ["active" "retired"]
   :transitions {:retire {:from ["active"] :to "retired"}
                 :revive {:from ["retired"] :to "active"}}})

(def entity
  "The built-in type whose entities are entity type definitions (ADR 0021)."
  {:name "entity"
   :attributes {:name {:type :string :required true}
                :aliases {:type :names :default []}
                :definition {:type :entity-definition :required true}}
   :unique [[:name]]
   :path-key :name
   :machines {:status {:use "active-retired"}}})

(def machine
  "The built-in type whose entities are named state machine definitions (ADR 0025)."
  {:name "machine"
   :attributes {:name {:type :string :required true}
                :aliases {:type :names :default []}
                :definition {:type :machine-definition :required true}}
   :unique [[:name]]
   :path-key :name
   :machines {:status {:use "active-retired"}}})

(def bootstrap
  "The fixed definitions the platform runs on. They change only with a platform upgrade."
  {:machines {"active-retired" active-retired}
   :types {"entity" entity "machine" machine}})
