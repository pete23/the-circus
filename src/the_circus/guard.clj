(ns the-circus.guard
  "Evaluating guards (ADR 0009). Pure: entities owned by the one being guarded are
  supplied by the caller.")

(defn holds?
  "True if `guard` holds for nested-form `doc`. `children` is `(fn [type via])` returning
  the nested-form entities of `type` whose reference `via` points at `doc`."
  [guard doc children]
  (let [check #(holds? % doc children)]
    (cond
      (contains? guard :all) (every? check (:all guard))
      (contains? guard :any) (boolean (some check (:any guard)))
      (contains? guard :not) (not (check (:not guard)))
      (contains? guard :eq) (let [[path value] (:eq guard)] (= value (get-in doc path)))
      (contains? guard :present) (some? (get-in doc (:present guard)))
      (contains? guard :children)
      (let [{:keys [type via quantifier where]} (:children guard)
            matches? #(or (nil? where) (holds? where % (constantly [])))
            found (children type via)]
        (case quantifier
          :any (boolean (some matches? found))
          :all (every? matches? found)
          :none (not-any? matches? found))))))
