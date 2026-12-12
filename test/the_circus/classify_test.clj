(ns the-circus.classify-test
  (:require [clojure.test :refer [deftest is testing]]
            [the-circus.classify :as classify]))

(def ^:private machine
  {:initial "draft"
   :states ["draft" "open" "closed"]
   :terminal ["closed"]
   :transitions {:publish {:from ["draft"] :to "open"}
                 :close {:from ["open"] :to "closed" :sets {:reason {}}}}
   :attributes {:reason {:type :string}}})

(def ^:private opening
  {:name "opening"
   :attributes {:title {:type :string :required true}
                :level {:type :enum :values ["junior" "senior"]}
                :headcount {:type :integer :min 1 :max 10}}
   :unique [[:title]]
   :machines {:status (assoc machine :inline true)}})

(defn- breaking? [old new] (classify/breaking? (classify/entity-type old new {})))

(deftest additive
  (testing "new optional attribute, or required with a default"
    (is (not (breaking? opening (assoc-in opening [:attributes :location] {:type :string}))))
    (is (not (breaking? opening (assoc-in opening [:attributes :remote]
                                          {:type :boolean :required true :default false})))))
  (testing "widening: new enum values, looser bounds, a dropped constraint"
    (is (not (breaking? opening (update-in opening [:attributes :level :values] conj "staff"))))
    (is (not (breaking? opening (assoc-in opening [:attributes :headcount :max] 20))))
    (is (not (breaking? opening (assoc opening :unique [])))))
  (testing "a new state and transition (ADR 0020)"
    (is (not (breaking? opening (-> opening
                                    (update-in [:machines :status :states] conj "paused")
                                    (assoc-in [:machines :status :transitions :pause]
                                              {:from ["open"] :to "paused"}))))))
  (testing "a new attachment whose required attributes have defaults"
    (is (not (classify/breaking?
              (classify/entity-type opening (assoc-in opening [:machines :approval] {:use "approval"})
                                    {"approval" (assoc-in machine [:attributes :note]
                                                          {:type :string :required true :default ""})}))))))

(deftest breaking
  (testing "removals"
    (is (breaking? opening (update opening :attributes dissoc :headcount)))
    (is (breaking? opening (update-in opening [:machines :status :transitions] dissoc :publish)))
    (is (breaking? opening (update-in opening [:attributes :level :values] pop))))
  (testing "narrowing"
    (is (breaking? opening (assoc-in opening [:attributes :headcount :max] 5)))
    (is (breaking? opening (assoc-in opening [:attributes :level :required] true)))
    (is (breaking? opening (assoc-in opening [:attributes :location] {:type :string :required true}))))
  (testing "requests that used to work stop working"
    (is (breaking? opening (assoc-in opening [:machines :status :transitions :close :sets :reason :required]
                                     true)))
    (is (breaking? opening (assoc opening :path-key :title))))
  (testing "a new unique constraint can fail on existing data"
    (is (breaking? opening (update opening :unique conj [:level]))))
  (testing "an existing state becoming terminal"
    (is (breaking? opening (update-in opening [:machines :status :terminal] conj "open")))))

(deftest guards
  (let [guarded (assoc-in opening [:machines :status :guards :publish] {:present [:title]})]
    (testing "a new guard can refuse what used to work"
      (is (breaking? opening guarded))
      (is (breaking? opening (assoc-in opening [:machines :status :transitions :publish :guard]
                                       {:present [:reason]}))))
    (testing "dropping a guard only allows more"
      (is (not (breaking? guarded opening))))))
