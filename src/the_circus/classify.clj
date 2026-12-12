(ns the-circus.classify
  "Is a change to a definition additive or breaking (ADR 0005)? A change is additive if
  it cannot fail and cannot change the meaning of any existing row or any previously
  valid request. Anything else is breaking.

  Each function returns findings, `{:path :breaking? :message}`; a change is additive
  only if no finding is breaking.")

(defn- finding [path breaking? message] {:path path :breaking? breaking? :message message})

(defn- added-attribute
  [path {:keys [required] :as attr}]
  (if (and required (not (contains? attr :default)))
    (finding path true "a new required attribute without a default: existing entities cannot conform")
    (finding path false (if (contains? attr :default)
                          "a new attribute; its default is written onto existing entities"
                          "a new optional attribute"))))

(def ^:private narrowing-bounds
  "Constraint key → predicate of (old new) that is true when the new bound is narrower."
  {:min (fn [o n] (and (some? n) (or (nil? o) (> n o))))
   :max (fn [o n] (and (some? n) (or (nil? o) (< n o))))
   :min-length (fn [o n] (and (some? n) (or (nil? o) (> n o))))
   :max-length (fn [o n] (and (some? n) (or (nil? o) (< n o))))
   :pattern (fn [o n] (and (some? n) (not= o n)))})

(defn- changed-attribute
  [path old new]
  (concat
   (when (not= (:type old) (:type new))
     [(finding (conj path :type) true "the type changed")])
   (when (and (:required new) (not (:required old)))
     [(finding (conj path :required) true "an optional attribute became required")])
   (when-let [removed (seq (remove (set (:values new)) (:values old)))]
     [(finding (conj path :values) true (str "enum values removed: " (vec removed)))])
   (when (seq (remove (set (:values old)) (:values new)))
     [(finding (conj path :values) false "new enum values")])
   (for [[k narrower?] narrowing-bounds
         :when (narrower? (get old k) (get new k))]
     (finding (conj path k) true (str (name k) " is narrower")))
   (when (and (:sensitive new) (not (:sensitive old)))
     [(finding (conj path :sensitive) false
               (str "now sensitive: kept in the vault from now on; earlier versions keep the value "
                    "in the main history, beyond erasure"))])
   (when (and (:sensitive old) (not (:sensitive new)))
     [(finding (conj path :sensitive) false "no longer sensitive: no longer erasable")])
   (when (and (not= (:default old) (:default new)) (contains? new :default))
     [(finding (conj path :default) false "the default changed; it applies to future writes only")])))

(defn- attributes
  [path old new]
  (concat
   (for [k (keys old) :when (not (contains? new k))]
     (finding (conj path k) true "an attribute was removed"))
   (for [[k attr] new :when (not (contains? old k))]
     (added-attribute (conj path k) attr))
   (mapcat (fn [[k attr]]
             (when-let [old-attr (get old k)]
               (changed-attribute (conj path k) old-attr attr)))
           new)))

(defn- transition-changes
  [path old new]
  (concat
   (when (not= (:to old) (:to new))
     [(finding (conj path :to) true "the target state changed")])
   (when-let [removed (seq (remove (set (:from new)) (:from old)))]
     [(finding (conj path :from) true (str "no longer leaves from " (vec removed)))])
   (when (seq (remove (set (:from old)) (:from new)))
     [(finding (conj path :from) false "leaves from more states")])
   (when (and (:guard new) (not= (:guard old) (:guard new)))
     [(finding (conj path :guard) true "a new or changed guard can refuse requests that used to work")])
   (when (and (:guard old) (not (:guard new)))
     [(finding (conj path :guard) false "a guard was removed")])
   (for [k (keys (:sets old)) :when (not (contains? (:sets new) k))]
     (finding (conj path :sets k) true "no longer sets this attribute: requests that send it fail"))
   (for [[k {:keys [required]}] (:sets new)
         :let [was (get-in old [:sets k])]
         :when (or (nil? was) (and required (not (:required was))))]
     (if required
       (finding (conj path :sets k) true "now requires this attribute: requests without it fail")
       (finding (conj path :sets k) false "may now set this attribute")))))

(defn machine
  "Findings for a change from machine definition `old` to `new` at `path`."
  [path old new]
  (let [old-states (set (:states old))
        new-states (set (:states new))]
    (concat
     (attributes (conj path :attributes) (:attributes old) (:attributes new))
     (when (not= (:initial old) (:initial new))
       [(finding (conj path :initial) true "the initial state changed")])
     (for [s (:states old) :when (not (new-states s))]
       (finding (conj path :states) true (str "state \"" s "\" was removed")))
     (for [s (:states new) :when (not (old-states s))]
       (finding (conj path :states) false (str "new state \"" s "\"")))
     (for [s (:terminal new)
           :when (and (old-states s) (not (some #{s} (:terminal old))))]
       (finding (conj path :terminal) true (str "existing state \"" s "\" became terminal")))
     (for [t (keys (:transitions old)) :when (not (contains? (:transitions new) t))]
       (finding (conj path :transitions t) true "a transition was removed"))
     (for [t (keys (:transitions new)) :when (not (contains? (:transitions old) t))]
       (finding (conj path :transitions t) false "a new transition"))
     (mapcat (fn [[t tr]]
               (when-let [old-tr (get-in old [:transitions t])]
                 (transition-changes (conj path :transitions t) old-tr tr)))
             (:transitions new)))))

(defn- attachments
  [old new named-machines]
  (concat
   (for [k (keys old) :when (not (contains? new k))]
     (finding [:machines k] true "a machine was detached"))
   (for [[k attachment] new
         :when (not (contains? old k))
         :let [m (if (:use attachment) (get named-machines (:use attachment)) attachment)
               blocking (for [[a attr] (:attributes m)
                              :when (and (:required attr) (not (contains? attr :default)))]
                          a)]]
     (if (seq blocking)
       (finding [:machines k] true (str "a new machine whose required attributes " (vec blocking)
                                        " have no default: existing entities cannot conform"))
       (finding [:machines k] false "a new machine; existing entities start in its initial state")))
   (for [[k attachment] new
         :let [old-guards (get-in old [k :guards])]
         :when (contains? old k)
         [t g] (:guards attachment)
         :when (not= g (get old-guards t))]
     (finding [:machines k :guards t] true "a new or changed guard can refuse requests that used to work"))
   (for [[k attachment] new
         :when (contains? old k)
         t (keys (get-in old [k :guards]))
         :when (not (contains? (:guards attachment) t))]
     (finding [:machines k :guards t] false "a guard was removed"))
   (mapcat (fn [[k attachment]]
             (when-let [old-attachment (get old k)]
               (cond
                 (not= (:use old-attachment) (:use attachment))
                 [(finding [:machines k] true "the attached machine changed")]

                 (not (:use attachment))
                 (machine [:machines k] old-attachment attachment))))
           new)))

(defn entity-type
  "Findings for a change from entity type definition `old` to `new`. `named-machines` is
  name → machine definition, for machines a new attachment uses."
  [old new named-machines]
  (concat
   (when (not= (:name old) (:name new))
     [(finding [:name] true "renaming is not built yet")])
   (attributes [:attributes] (:attributes old) (:attributes new))
   (for [k (keys (:references old)) :when (not (contains? (:references new) k))]
     (finding [:references k] true "a reference was removed"))
   (for [[k {:keys [required]}] (:references new) :when (not (contains? (:references old) k))]
     (finding [:references k] (boolean required)
              (if required
                "a new required reference: existing entities cannot conform"
                "a new optional reference")))
   (for [[k r] (:references new)
         :let [o (get-in old [:references k])]
         :when (and o (not= o r))]
     (finding [:references k] true "a reference changed"))
   (for [u (:unique new) :when (not (some #{u} (:unique old)))]
     (finding [:unique] true (str "a new unique constraint " u " can fail on existing entities")))
   (for [u (:unique old) :when (not (some #{u} (:unique new)))]
     (finding [:unique] false (str "unique constraint " u " was dropped")))
   (when (not= (:path-key old) (:path-key new))
     [(finding [:path-key] true "the path key changed: existing URLs stop resolving or may clash")])
   (attachments (:machines old) (:machines new) named-machines)))

(defn breaking?
  "True if any finding is breaking."
  [findings]
  (boolean (some :breaking? findings)))
