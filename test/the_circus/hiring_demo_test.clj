(ns the-circus.hiring-demo-test
  "The demo from docs/business-spec.md, as far as it is built: a hiring pipeline defined
  through the API, driven through its lifecycle, guarded, changed under live data, and
  read back in time."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as json]
            [the-circus.http :as http]
            [the-circus.registry :as registry]
            [the-circus.system :as system]
            [the-circus.xtdb :as xtdb])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Instant]))

(def ^:private ^:dynamic *base* nil)
(def ^:private ^:dynamic *sys* nil)

(use-fixtures :once
  (fn [run]
    (let [sys (system/start (system/config {:the-circus.xtdb/node {:dir nil}
                                            :the-circus.http/server {:port 0}}))]
      (try
        (binding [*base* (str "http://localhost:" (http/port (:the-circus.http/server sys)))
                  *sys* sys]
          (run))
        (finally (system/stop sys))))))

(def ^:private client (HttpClient/newHttpClient))

(defn- call
  [method path & {:keys [body headers]}]
  (let [builder (-> (HttpRequest/newBuilder (URI. (str *base* path)))
                    (.method method (if body
                                      (HttpRequest$BodyPublishers/ofString (json/write-value-as-string body))
                                      (HttpRequest$BodyPublishers/noBody)))
                    (.header "content-type" "application/json"))
        _ (doseq [[k v] headers] (.header builder k v))
        response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode response)
     :body (json/read-value (.body response) json/keyword-keys-object-mapper)}))

(defn- ok
  "Calls, asserts a 2xx, returns the body."
  [method path & args]
  (let [{:keys [status body]} (apply call method path args)]
    (is (<= 200 status 299) (str method " " path " -> " status " " body))
    body))

(def ^:private ref-to (fn [type & {:as more}] (merge {:type type :cardinality "one" :ownership "associated"
                                                      :required true}
                                                     more)))

(def ^:private model
  [{:op "create" :type "machine"
    :body {:name "email-confirmation"
           :definition {:name "email-confirmation"
                        :attributes {:address {:type "string" :required true :sensitive true}
                                     :confirmed-at {:type "instant"}}
                        :initial "unconfirmed"
                        :states ["unconfirmed" "confirmed"]
                        :terminal ["confirmed"]
                        :transitions {:confirm {:from ["unconfirmed"] :to "confirmed"
                                                :sets {:confirmed-at {:required true}}}}}}}
   {:op "create" :type "entity"
    :body {:name "opening"
           :definition {:name "opening"
                        :attributes {:title {:type "string" :required true}}
                        :unique [["title"]]
                        :machines {:status {:inline true :initial "open" :states ["open" "closed"]
                                            :terminal ["closed"]
                                            :transitions {:close {:from ["open"] :to "closed"}}}}}}}
   {:op "create" :type "entity"
    :body {:name "candidate"
           :definition {:name "candidate"
                        :attributes {:handle {:type "string" :required true}
                                     :name {:type "string" :required true :sensitive true}}
                        :unique [["handle"]]
                        :path-key "handle"
                        :machines {:email {:use "email-confirmation"}}}}}
   {:op "create" :type "entity"
    :body {:name "application"
           :definition
           {:name "application"
            :attributes {:salary-ask {:type "money"}}
            :references {:candidate (ref-to "candidate") :opening (ref-to "opening")}
            :unique [["candidate" "opening"]]
            :machines
            {:status
             {:inline true
              :attributes {:rejection-reason {:type "string"}}
              :initial "applied"
              :states ["applied" "interviewing" "offered" "hired" "rejected" "withdrawn"]
              :terminal ["hired" "rejected" "withdrawn"]
              :transitions {:interview {:from ["applied"] :to "interviewing"}
                            :offer {:from ["interviewing"] :to "offered"}
                            :hire {:from ["offered"] :to "hired"}
                            :reject {:from ["applied" "interviewing" "offered"] :to "rejected"
                                     :sets {:rejection-reason {:required true}}}
                            :withdraw {:from ["applied" "interviewing" "offered"] :to "withdrawn"}}
              ;; The offer is the actual thing: an entity owned by the application.
              :guards {:offer {:children {:type "offer" :via "application" :quantifier "any"
                                          :where {:eq [["status" "state"] "extended"]}}}
                       :hire {:children {:type "offer" :via "application" :quantifier "any"
                                         :where {:eq [["status" "state"] "accepted"]}}}}}}}}}
   {:op "create" :type "entity"
    :body {:name "offer"
           :definition {:name "offer"
                        :attributes {:salary {:type "money" :required true}
                                     :start-date {:type "date" :required true}}
                        :references {:application (ref-to "application" :ownership "owned")}
                        :machines {:status {:inline true :initial "draft"
                                            :states ["draft" "extended" "accepted" "declined"]
                                            :terminal ["accepted" "declined"]
                                            :transitions {:extend {:from ["draft"] :to "extended"}
                                                          :accept {:from ["extended"] :to "accepted"}
                                                          :decline {:from ["extended"]
                                                                    :to "declined"}}}}}}}])

(deftest hiring-pipeline
  (testing "1. an agent defines the model, in one batch"
    (is (= 5 (count (:results (ok "POST" "/batch" :body {:ops model}))))))

  (let [{[opening ada bob] :results}
        (ok "POST" "/batch"
            :body {:ops [{:op "create" :type "opening" :$id "o" :body {:title "Platform engineer"}}
                         {:op "create" :type "candidate" :$id "ada"
                          :body {:handle "ada" :name "Ada L" :email {:address "ada@example.com"}}}
                         {:op "create" :type "candidate" :$id "bob"
                          :body {:handle "bob" :name "Bob B" :email {:address "bob@example.com"}}}
                         {:op "create" :type "application" :$id "a1"
                          :body {:candidate "$ada" :opening "$o" :salary-ask {:amount "90000"
                                                                              :currency "GBP"}}}
                         {:op "create" :type "application" :$id "a2"
                          :body {:candidate "$bob" :opening "$o"}}]}
            :headers {"circus-actor" "recruiter-agent"})
        apps (ok "GET" "/e/application")
        a1 (:id (first (filter #(= (:id ada) (:candidate %)) apps)))
        a2 (:id (first (filter #(= (:id bob) (:candidate %)) apps)))
        before-offer (atom nil)]

    (testing "2. applications move only by named transitions"
      (ok "POST" (str "/e/application/" a1 "/t/status/interview"))
      (ok "POST" (str "/e/application/" a2 "/t/status/interview"))
      (is (= 422 (:status (call "PATCH" (str "/e/application/" a1) :body {:status {:state "hired"}})))))

    (testing "a candidate applies to an opening once"
      (is (= 409 (:status (call "POST" "/e/application"
                                :body {:candidate (:id ada) :opening (:id opening)})))))

    (testing "the offer transition is guarded by an extended offer (the offer is an entity)"
      (is (= 409 (:status (call "POST" (str "/e/application/" a1 "/t/status/offer")))))
      (reset! before-offer (str (Instant/now)))
      (let [offer (ok "POST" "/e/offer" :body {:application a1 :start-date "2027-02-01"
                                               :salary {:amount "95000" :currency "GBP"}})]
        (is (= 409 (:status (call "POST" (str "/e/application/" a1 "/t/status/offer"))))
            "a draft offer is not enough")
        (ok "POST" (str "/e/offer/" (:id offer) "/t/status/extend"))
        (ok "POST" (str "/e/application/" a1 "/t/status/offer"))

        (testing "accepting: hire, reject the other application and close the opening, atomically"
          (is (= 409 (:status (call "POST" (str "/e/application/" a1 "/t/status/hire"))))
              "not before the offer is accepted")
          (ok "POST" (str "/e/offer/" (:id offer) "/t/status/accept"))
          (let [{:keys [tx-id]}
                (ok "POST" "/batch"
                    :body {:ops [{:op "transition" :type "application" :id a1
                                  :field "status" :transition "hire"}
                                 {:op "transition" :type "application" :id a2
                                  :field "status" :transition "reject"
                                  :body {:rejection-reason "position filled"}}
                                 {:op "transition" :type "opening" :id (:id opening)
                                  :field "status" :transition "close"}]})]
            (is (= "hired" (get-in (ok "GET" (str "/e/application/" a1)) [:status :state])))
            (is (= "position filled" (get-in (ok "GET" (str "/e/application/" a2))
                                             [:status :rejection-reason])))
            (is (= tx-id (:tx-id (last (ok "GET" (str "/e/opening/" (:id opening) "/history"))))))))))

    (testing "3. an additive change under live data: candidates gain a source, defaulted"
      (is (= 2 (:migrated (ok "PATCH" "/m/candidate"
                              :body {:attributes {:source {:type "enum" :values ["referral" "inbound"]
                                                           :required true :default "inbound"}}}))))
      (is (= "inbound" (:source (ok "GET" "/e/candidate/ada")))))

    (testing "4. a breaking change with a transformation: split the candidate's name (ADR 0005, 0006)"
      (let [before-split (str (Instant/now))
            change {:patch {:attributes {:name nil
                                         :given-name {:type "string" :required true :sensitive true}
                                         :family-name {:type "string" :required true :sensitive true}}}
                    :transform (str "$ ~> |$|{\"given-name\": $substringBefore(name, \" \"), "
                                    "\"family-name\": $substringAfter(name, \" \")}, [\"name\"]|")}
            breaking {"circus-breaking" "acknowledged" "circus-reason" "split names for payroll"}]
        (is (= 428 (:status (call "POST" "/m/candidate/breaking-changes" :body change)))
            "a breaking change needs a reason and the header")
        (is (= 409 (:status (call "PATCH" "/m/candidate" :body (:patch change))))
            "and it cannot go through PATCH")
        (let [dry (ok "POST" "/m/candidate/breaking-changes" :body change :headers breaking)]
          (is (= {:checked 2 :migrated 2 :non-conforming 0}
                 (select-keys dry [:checked :migrated :non-conforming])))
          (is (= "Ada L" (:name (ok "GET" "/e/candidate/ada"))) "the dry run wrote nothing")
          (is (= 409 (:status (call "POST" "/m/candidate/breaking-changes"
                                    :body (assoc change :confirm "not-the-token") :headers breaking))))
          (ok "POST" "/m/candidate/breaking-changes"
              :body (assoc change :confirm (:token dry)) :headers breaking))
        (let [ada-now (ok "GET" "/e/candidate/ada")]
          (is (= ["Ada" "L"] [(:given-name ada-now) (:family-name ada-now)]))
          (is (not (contains? ada-now :name))))
        (is (= "Ada L" (:name (ok "GET" (str "/e/candidate/ada?valid-at=" before-split))))
            "history is not rewritten")
        (is (= "split names for payroll"
               (get-in (last (ok "GET" "/e/candidate/ada/history")) [:provenance :reason])))))

    (testing "5. a breaking change that leaves data invalid: offers now need right-to-work checks"
      (let [breaking {"circus-breaking" "acknowledged" "circus-reason" "new compliance rule"}
            change {:patch {:attributes {:right-to-work {:type "boolean" :required true}}}}
            dry (ok "POST" "/m/offer/breaking-changes" :body change :headers breaking)]
        (is (= 1 (:non-conforming dry)))
        (ok "POST" "/m/offer/breaking-changes" :body (assoc change :confirm (:token dry)) :headers breaking)
        (let [[{offer-id :id}] (ok "GET" "/e/offer/non-conforming")]
          (is offer-id "the offer is on the worklist")
          (is (= 409 (:status (call "PATCH" (str "/e/offer/" offer-id) :body {:right-to-work true})))
              "an invalid entity is fixed by repair, not by an ordinary update")
          (ok "POST" (str "/e/offer/" offer-id "/repair") :body {:right-to-work true})
          (is (empty? (ok "GET" "/e/offer/non-conforming")))
          (is (= "repair" (:op (last (ok "GET" (str "/e/offer/" offer-id "/history"))))))
          (is (= 422 (:status (call "POST" (str "/e/offer/" offer-id "/repair") :body {})))
              "only a non-conforming entity can be repaired"))))

    (testing "7. erasure: Ada's personal data goes, the pipeline's history stays (ADR 0019)"
      (let [{:keys [node registry]} {:node (:the-circus.xtdb/node *sys*)
                                     :registry (:the-circus.registry/registry *sys*)}
            candidate (registry/compiled-type registry "candidate")
            raw #(xtdb/q node [(str "SELECT * FROM " (name %)
                                    " FOR ALL VALID_TIME FOR ALL SYSTEM_TIME WHERE _id = ?")
                               (parse-uuid (:id ada))])]
        (testing "sensitive attributes were never in the main table"
          (is (seq (raw (:table candidate))))
          (is (not-any? #(contains? % :given-name) (raw (:table candidate))))
          (is (some #(= "Ada" (:given-name %)) (raw (:vault candidate)))))
        (is (= 428 (:status (call "POST" "/e/candidate/ada/erase"))) "erasure needs a reason")
        (ok "POST" "/e/candidate/ada/erase" :headers {"circus-reason" "subject access request #42"})
        (let [now (ok "GET" "/e/candidate/ada")
              versions (ok "GET" "/e/candidate/ada/history")]
          (is (= "ada" (:handle now)) "what is not sensitive stays")
          (is (not-any? #(contains? (:entity %) :given-name) versions) "gone from every version")
          (is (not-any? #(get-in % [:entity :email :address]) versions))
          (is (= "inbound" (:source now)))
          (is (= "erase" (:op (last versions))) "the erasure is itself in the history")
          (is (= "subject access request #42" (get-in (last versions) [:provenance :reason]))))
        (is (empty? (raw (:vault candidate))) "the vault record is gone, at every valid and system time")
        (is (= 409 (:status (call "POST" "/e/candidate/ada/t/email/confirm"
                                  :body {:confirmed-at "2026-12-12T10:00:00Z"})))
            "an erased entity is read-only")
        (is (= "Bob" (:given-name (ok "GET" "/e/candidate/bob"))) "other candidates are untouched")
        (is (= (:id ada) (:candidate (ok "GET" (str "/e/application/" a1))))
            "references to the erased candidate still resolve")
        (is (empty? (ok "GET" "/e/candidate/non-conforming")) "an erased entity is not on the worklist")))

    (testing "6. time travel: the pipeline as it was before the offer"
      (is (= "interviewing" (get-in (ok "GET" (str "/e/application/" a1 "?valid-at=" @before-offer))
                                    [:status :state])))
      (is (= ["create" "transition" "transition" "transition"]
             (map :op (ok "GET" (str "/e/application/" a1 "/history")))))
      (is (= "recruiter-agent" (get-in (first (ok "GET" (str "/e/application/" a1 "/history")))
                                       [:provenance :actor]))))))
