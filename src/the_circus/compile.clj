(ns the-circus.compile
  "Turns a definition into what the writer needs: Malli schemas for the nested form of an
  entity, a JSON decoder, and the resolved state machines of each attachment.

  The nested form is what the API speaks: attributes and references at the top level,
  each machine instance as a map under its field, `{:status {:state \"applied\" ...}}`."
  (:require [malli.core :as m]
            [malli.error :as me]
            [malli.experimental.time :as met]
            [malli.experimental.time.transform :as mett]
            [malli.registry :as mr]
            [malli.transform :as mt]
            [the-circus.metamodel :as mm]))

(def ^:private registry
  (mr/composite-registry (m/default-schemas) (met/schemas)))

(def ^:private json-transformer
  (mt/transformer mt/json-transformer mett/time-transformer))

(defn- value-schema
  [{:keys [type values min max min-length max-length pattern]}]
  (let [bounds (cond-> {} min (assoc :min min) max (assoc :max max))
        lengths (cond-> {} min-length (assoc :min min-length) max-length (assoc :max max-length))]
    (case type
      :string (cond-> [:string lengths] pattern (as-> s [:and s [:re (re-pattern pattern)]]))
      :integer [:int bounds]
      :decimal [:and number? [:fn {:error/message "out of range"}
                              #(and (or (nil? min) (>= % min)) (or (nil? max) (<= % max)))]]
      :boolean :boolean
      :date :time/local-date
      :instant :time/instant
      :enum (into [:enum] values)
      :money [:map {:closed true}
              [:amount [:re #"^-?\d+(\.\d+)?$"]]
              [:currency [:re #"^[A-Z]{3}$"]]]
      :quantity [:map {:closed true} [:value number?] [:unit :string]]
      :names [:vector [:re mm/name-pattern]]
      :entity-definition mm/EntityDefinition
      :machine-definition mm/MachineDefinition)))

(defn- entries
  [attributes]
  (for [[k attr] attributes]
    [k {:optional (not (:required attr))} (value-schema attr)]))

(defn- instance-schema
  [{:keys [attributes states]}]
  (into [:map {:closed true} [:state (into [:enum] states)]] (entries attributes)))

(defn- attachment-machine
  "The machine an attachment runs: the named one it uses, or its inline definition."
  [attachment machines]
  (if-let [machine-name (:use attachment)]
    (or (get machines machine-name)
        (throw (ex-info (str "unknown machine " machine-name) {:type ::unknown-machine})))
    (dissoc attachment :inline)))

(defn- sensitive-keys
  "Stored keys of sensitive attributes: top-level ones, and `:field/attr` for those of
  machine instances (ADR 0019)."
  [definition resolved]
  (set (concat (for [[k {:keys [sensitive]}] (:attributes definition) :when sensitive] k)
               (for [[field machine] resolved
                     [k {:keys [sensitive]}] (:attributes machine)
                     :when sensitive]
                 (keyword (name field) (name k))))))

(defn compile-type
  "Compiles an entity type `definition` against the named `machines` (name → machine
  definition). Returns a map with the definition, the resolved `:machines` (field →
  machine definition), `:sensitive` (stored keys kept in the vault) and `:schema`, the
  Malli schema of the nested form."
  [definition machines]
  (let [resolved (update-vals (:machines definition) #(attachment-machine % machines))
        schema (m/schema
                (-> [:map {:closed true}]
                    (into (entries (:attributes definition)))
                    (into (for [[k {:keys [required]}] (:references definition)]
                            [k {:optional (not required)} :uuid]))
                    (into (for [[k machine] resolved] [k (instance-schema machine)])))
                {:registry registry})]
    {:definition definition
     :machines resolved
     :sensitive (sensitive-keys definition resolved)
     :schema schema
     :decode (m/decoder schema json-transformer)
     :explain (m/explainer schema)}))

(defn decode
  "Decodes JSON-shaped values in a nested-form `doc` (strings to instants, dates,
  keywords) using `compiled`. Values already decoded are left alone."
  [compiled doc]
  ((:decode compiled) doc))

(defn problems
  "Returns humanized problems with a nested-form `doc`, or nil if it is valid."
  [compiled doc]
  (some-> ((:explain compiled) doc) me/humanize))
