(ns the-circus.ops
  "Operations as pure functions: given a compiled type, the current entity (nested form)
  and a request body, produce the next entity or throw. Also the mapping between the
  nested form the API speaks and the flat rows XTDB stores."
  (:require [the-circus.compile :as compile])
  (:import [java.time ZonedDateTime]))

(def system-namespace
  "Keyword namespace of the system columns on every version (ADR 0024). XTDB reserves
  a leading underscore, so these are `:circus/op` and `:circus/transition`, and no field
  may be called `circus`."
  "circus")

(defn- invalid
  [message data]
  (throw (ex-info message (assoc data :type ::invalid))))

(defn- validated
  [compiled doc]
  (let [doc (compile/decode compiled doc)]
    (when-let [problems (compile/problems compiled doc)]
      (invalid "the entity would not be valid" {:problems problems}))
    doc))

(defn- with-defaults
  [attributes body]
  (reduce-kv (fn [doc k {:keys [default] :as attr}]
               (if (and (contains? attr :default) (not (contains? doc k)))
                 (assoc doc k default)
                 doc))
             body
             attributes))

(defn create
  "Returns the nested-form entity created from `body`. Each machine instance starts in
  its initial state; the body may supply a machine's attributes but never its state.
  Throws `::invalid`."
  [{:keys [definition machines] :as compiled} body]
  (doseq [[field instance] (select-keys body (keys machines))
          :when (contains? instance :state)]
    (invalid "a machine's state is set by its transitions, not on create" {:field field}))
  (validated compiled
             (reduce-kv (fn [doc field machine]
                          (assoc doc field (-> (with-defaults (:attributes machine) (get body field {}))
                                               (assoc :state (:initial machine)))))
                        (with-defaults (:attributes definition) body)
                        machines)))

(defn merge-patch
  "Applies JSON merge `patch` (RFC 7396) to `target`: maps merge recursively, `nil`
  removes, anything else replaces."
  [target patch]
  (reduce-kv (fn [t k v]
               (cond
                 (nil? v) (dissoc t k)
                 (and (map? v) (map? (get t k))) (assoc t k (merge-patch (get t k) v))
                 :else (assoc t k v)))
             (or target {})
             patch))

(defn update-entity
  "Returns `current` with merge patch `body` applied. Machine instances cannot be
  changed this way (ADR 0004). Throws `::invalid`."
  [{:keys [machines] :as compiled} current body]
  (when-let [fields (seq (filter (set (keys machines)) (keys body)))]
    (invalid "machine instances change only through transitions" {:fields (vec fields)}))
  (validated compiled (merge-patch current body)))

(defn repair
  "Returns `current` with merge patch `body` applied, machine instances included: the
  one way to fix an entity a breaking change left invalid (ADR 0005). The result must be
  valid. Throws `::invalid`."
  [compiled current body]
  (validated compiled (merge-patch current body)))

(defn- new-defaults
  "Defaults of attributes in `new-attributes` that are not in `old-attributes`."
  [old-attributes new-attributes]
  (into {} (for [[k attr] new-attributes
                 :when (and (contains? attr :default) (not (contains? old-attributes k)))]
             [k (:default attr)])))

(defn materialise
  "Returns `doc`, written under `old` compiled type, as it must be under `new` after an
  additive change: defaults of new attributes filled in, and each new machine instance
  started in its initial state (ADR 0005). Changed defaults of existing attributes are
  not applied; they affect future writes only."
  [old new doc]
  (let [top (new-defaults (get-in old [:definition :attributes]) (get-in new [:definition :attributes]))
        doc (merge top doc)]
    (reduce-kv (fn [doc field machine]
                 (if-let [old-machine (get-in old [:machines field])]
                   (update doc field #(merge (new-defaults (:attributes old-machine)
                                                           (:attributes machine))
                                             %))
                   (assoc doc field (-> (new-defaults {} (:attributes machine))
                                        (assoc :state (:initial machine))))))
               doc
               (:machines new))))

(defn transition
  "Returns `current` after `transition-name` on the machine attached at `field`, with
  `body` setting the attributes the transition declares it `sets`. Throws `::invalid`,
  or `::illegal-transition` if the instance is not in a state the transition leaves from."
  [{:keys [machines] :as compiled} current field transition-name body]
  (let [machine (or (get machines field)
                    (invalid (str "no machine is attached at " (name field)) {:field field}))
        {:keys [from to sets]} (or (get-in machine [:transitions transition-name])
                                   (invalid (str "no transition " (name transition-name) " on "
                                                 (name field))
                                            {:field field :transition transition-name}))
        state (get-in current [field :state])]
    (when-not (some #{state} from)
      (throw (ex-info (str (name transition-name) " cannot leave " state)
                      {:type ::illegal-transition :state state :from from})))
    (when-let [extra (seq (remove (set (keys sets)) (keys body)))]
      (invalid (str (name transition-name) " does not set " (pr-str (vec extra)))
               {:allowed (vec (keys sets))}))
    (when-let [missing (seq (for [[k {:keys [required]}] sets
                                  :when (and required (nil? (get body k)))]
                              k))]
      (invalid (str (name transition-name) " requires " (pr-str (vec missing))) {}))
    (validated compiled (update current field merge body {:state to}))))

(defn ->row
  "Flattens a nested-form entity into the row XTDB stores: machine instance attributes
  become `:field/attr` keys, and nils are dropped."
  [{:keys [machines]} id doc op transition-name]
  (let [flat (reduce-kv (fn [row k v]
                          (if (contains? machines k)
                            (into row (for [[ik iv] v] [(keyword (name k) (name ik)) iv]))
                            (assoc row k v)))
                        {}
                        doc)]
    (-> (into {} (remove (comp nil? val)) flat)
        (assoc :xt/id id
               (keyword system-namespace "op") (name op))
        (cond-> transition-name (assoc (keyword system-namespace "transition") transition-name)))))

(defn without-keys
  "Nested-form `doc` without the attributes whose stored keys are in `ks`."
  [{:keys [machines]} doc ks]
  (reduce (fn [d k]
            (if-let [ns (namespace k)]
              (if (contains? machines (keyword ns)) (update d (keyword ns) dissoc (keyword (name k))) d)
              (dissoc d k)))
          doc
          ks))

(defn- normalise
  [v]
  (if (instance? ZonedDateTime v) (.toInstant ^ZonedDateTime v) v))

(defn ->entity
  "The nested form of a stored `row`: `{:id .. :entity {..} :circus {..}}`, where
  `:circus` holds the system columns and any XTDB temporal columns."
  [{:keys [machines]} row]
  (reduce-kv (fn [acc k v]
               (let [v (normalise v)
                     ns (namespace k)]
                 (cond
                   (= :xt/id k) (assoc acc :id v)
                   (= "xt" ns) (assoc-in acc [:circus (keyword (name k))] v)
                   (= system-namespace ns) (assoc-in acc [:circus (keyword (name k))] v)
                   (and ns (contains? machines (keyword ns))) (assoc-in acc [:entity (keyword ns)
                                                                             (keyword (name k))] v)
                   :else (assoc-in acc [:entity k] v))))
             {:entity {}}
             row))
