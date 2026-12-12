(ns the-circus.metamodel-test
  (:require [clojure.test :refer [deftest is testing]]
            [the-circus.metamodel :as mm]))

(def ^:private email-confirmation
  {:name "email-confirmation"
   :attributes {:address {:type :string :required true :sensitive true}
                :sent-at {:type :instant}
                :confirmed-at {:type :instant}}
   :initial "unconfirmed"
   :states ["unconfirmed" "sent" "confirmed" "expired"]
   :terminal ["confirmed" "expired"]
   :transitions {:send {:from ["unconfirmed" "sent"] :to "sent" :sets {:sent-at {:required true}}}
                 :confirm {:from ["sent"] :to "confirmed" :sets {:confirmed-at {:required true}}}
                 :expire {:from ["sent"] :to "expired"}}})

(def ^:private application
  {:name "application"
   :attributes {:submitted-at {:type :instant :required true}
                :source {:type :enum :values ["referral" "inbound" "agency"]}
                :salary-ask {:type :money}}
   :references {:candidate {:type "candidate" :cardinality :one :ownership :associated :required true}
                :opening {:type "opening" :cardinality :one :ownership :associated :required true}}
   :unique [[:candidate :opening]]
   :machines {:status {:inline true
                       :attributes {:rejection-reason {:type :string}}
                       :initial "applied"
                       :states ["applied" "screening" "interviewing" "offered"
                                "hired" "rejected" "withdrawn"]
                       :terminal ["hired" "rejected" "withdrawn"]
                       :transitions {:screen {:from ["applied"] :to "screening"}
                                     :interview {:from ["screening"] :to "interviewing"}
                                     :offer {:from ["interviewing"] :to "offered"}
                                     :hire {:from ["offered"] :to "hired"}
                                     :reject {:from ["applied" "screening" "interviewing" "offered"]
                                              :to "rejected"
                                              :sets {:rejection-reason {:required true}}}
                                     :withdraw {:from ["applied" "screening" "interviewing" "offered"]
                                                :to "withdrawn"}}}}})

(def ^:private candidate
  {:name "candidate"
   :attributes {:email {:type :string :required true :sensitive true}
                :name {:type :string :required true :sensitive true}}
   :unique [[:email]]
   :path-key :email
   :machines {:email-confirmation {:use "email-confirmation"}}})

(def ^:private context {:types #{"candidate" "opening"} :machines #{"email-confirmation"}})

(defn- messages [problems] (set (map :message problems)))

(deftest bootstrap-is-sound
  (is (empty? (mm/machine-definition-problems mm/active-retired)))
  (doseq [[_ definition] (:types mm/bootstrap)]
    (is (empty? (mm/entity-definition-problems definition {:machines #{"active-retired"} :builtin? true}))
        (:name definition))))

(deftest examples-are-sound
  (is (empty? (mm/machine-definition-problems email-confirmation)))
  (is (empty? (mm/entity-definition-problems application context)))
  (is (empty? (mm/entity-definition-problems candidate context))))

(deftest shape
  (testing "unknown keys are refused, so agents learn the vocabulary"
    (is (seq (mm/entity-definition-problems (assoc application :colour "red") context))))
  (testing "names are kebab-case"
    (is (seq (mm/entity-definition-problems (assoc application :name "Application") context)))
    (is (seq (mm/entity-definition-problems (assoc-in application [:attributes :submittedAt]
                                                      {:type :instant})
                                            context))))
  (testing "reserved attribute types are for the bootstrap only"
    (is (= #{":names is reserved for built-in definitions"}
           (messages (mm/entity-definition-problems
                      (assoc-in application [:attributes :tags] {:type :names})
                      context))))))

(deftest machine-integrity
  (testing "transitions must use declared states"
    (is (= #{"\"limbo\" is not a declared state"}
           (messages (mm/machine-definition-problems
                      (assoc-in email-confirmation [:transitions :expire :to] "limbo"))))))
  (testing "initial must be a declared state"
    (is (= #{"\"new\" is not a declared state"}
           (messages (mm/machine-definition-problems (assoc email-confirmation :initial "new"))))))
  (testing "nothing leaves a terminal state"
    (is (= #{"\"confirmed\" is terminal"}
           (messages (mm/machine-definition-problems
                      (assoc-in email-confirmation [:transitions :expire :from] ["confirmed"]))))))
  (testing "a transition sets only its own machine's attributes (ADR 0024, 0025)"
    (is (= #{"a transition sets only its own machine's attributes"}
           (messages (mm/entity-definition-problems
                      (assoc-in application [:machines :status :transitions :hire :sets]
                                {:salary-ask {:required true}})
                      context))))))

(deftest entity-integrity
  (testing "references point at known types"
    (is (= #{"\"opening\" is not a known entity type"}
           (messages (mm/entity-definition-problems application {:types #{"candidate"}})))))
  (testing "a type may refer to itself"
    (is (empty? (mm/entity-definition-problems
                 (assoc-in candidate [:references :referred-by]
                           {:type "candidate" :cardinality :one :ownership :associated})
                 context))))
  (testing "attachments name known machines"
    (is (= #{"\"email-confirmation\" is not a known machine"}
           (messages (mm/entity-definition-problems candidate {})))))
  (testing "field names are unique across attributes, references and machines"
    (is (= #{"a field name is used more than once"}
           (messages (mm/entity-definition-problems
                      (assoc-in candidate [:attributes :email-confirmation] {:type :string})
                      context)))))
  (testing "the path key is a single-attribute unique constraint (ADR 0022)"
    (is (= #{"the path key must be a single-attribute unique constraint"}
           (messages (mm/entity-definition-problems (dissoc candidate :unique) context)))))
  (testing "enums need values, and defaults conform"
    (is (= #{"an enum needs values"}
           (messages (mm/entity-definition-problems
                      (update-in application [:attributes :source] dissoc :values)
                      context))))
    (is (= #{"default does not conform to the attribute's type"}
           (messages (mm/entity-definition-problems
                      (assoc-in application [:attributes :source :default] "carrier-pigeon")
                      context))))))
