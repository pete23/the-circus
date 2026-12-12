(ns the-circus.guard-test
  (:require [clojure.test :refer [deftest is]]
            [the-circus.guard :as guard]))

(def ^:private application {:status {:state "interviewing"} :salary-ask {:amount "1" :currency "GBP"}})

(defn- offers [& states] (fn [_ _] (for [s states] {:status {:state s}})))

(def ^:private extended-offer
  {:children {:type "offer" :via :application :quantifier :any
              :where {:eq [[:status :state] "extended"]}}})

(deftest clauses
  (is (guard/holds? {:eq [[:status :state] "interviewing"]} application (offers)))
  (is (guard/holds? {:present [:salary-ask]} application (offers)))
  (is (not (guard/holds? {:not {:present [:salary-ask]}} application (offers))))
  (is (guard/holds? {:all [{:present [:salary-ask]} {:eq [[:status :state] "interviewing"]}]}
                    application (offers)))
  (is (guard/holds? {:any [{:present [:nope]} {:present [:salary-ask]}]} application (offers))))

(deftest children
  (is (not (guard/holds? extended-offer application (offers))))
  (is (not (guard/holds? extended-offer application (offers "draft"))))
  (is (guard/holds? extended-offer application (offers "draft" "extended")))
  (is (guard/holds? (assoc-in extended-offer [:children :quantifier] :none) application (offers "draft")))
  (is (guard/holds? (assoc-in extended-offer [:children :quantifier] :all) application (offers)))
  (is (not (guard/holds? (assoc-in extended-offer [:children :quantifier] :all) application
                         (offers "draft" "extended")))))
