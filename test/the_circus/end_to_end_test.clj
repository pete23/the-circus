(ns the-circus.end-to-end-test
  "One entity type and one state machine, through the real HTTP API, on an in-memory
  XTDB. Each step names the decision it exercises."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as json]
            [the-circus.http :as http]
            [the-circus.system :as system])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Instant]
           [java.util.concurrent TimeUnit]))

(def ^:private ^:dynamic *base* nil)

(use-fixtures :once
  (fn [run]
    (let [sys (system/start (system/config {:the-circus.xtdb/node {:dir nil}
                                            :the-circus.http/server {:port 0}}))]
      (try
        (binding [*base* (str "http://localhost:" (http/port (:the-circus.http/server sys)))]
          (run))
        (finally (system/stop sys))))))

(def ^:private client (HttpClient/newHttpClient))

(defn- call-raw
  "Makes a request; returns the `HttpResponse` with a string body."
  [method path & {:keys [headers]}]
  (let [builder (-> (HttpRequest/newBuilder (URI. (str *base* path)))
                    (.method method (HttpRequest$BodyPublishers/noBody)))]
    (doseq [[k v] headers] (.header builder k v))
    (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))))

(defn- call-raw-post
  "POSTs JSON; returns `{:status}` without parsing the body."
  [path body]
  (let [response (.send client (-> (HttpRequest/newBuilder (URI. (str *base* path)))
                                   (.header "content-type" "application/json")
                                   (.POST (HttpRequest$BodyPublishers/ofString
                                           (json/write-value-as-string body)))
                                   (.build))
                        (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode response)}))

(defn- call
  "Makes a request; returns `{:status :body}` with the body parsed."
  [method path & {:keys [body headers]}]
  (let [publisher (if body
                    (HttpRequest$BodyPublishers/ofString
                     (if (string? body) body (json/write-value-as-string body)))
                    (HttpRequest$BodyPublishers/noBody))
        builder (-> (HttpRequest/newBuilder (URI. (str *base* path)))
                    (.method method publisher)
                    (.header "content-type" "application/json"))
        _ (doseq [[k v] headers] (.header builder k v))
        response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode response)
     :body (json/read-value (.body response) json/keyword-keys-object-mapper)}))

(def ^:private email-confirmation
  {:name "email-confirmation"
   :attributes {:address {:type "string" :required true :sensitive true}
                :confirmed-at {:type "instant"}}
   :initial "unconfirmed"
   :states ["unconfirmed" "confirmed"]
   :terminal ["confirmed"]
   :transitions {:confirm {:from ["unconfirmed"] :to "confirmed" :sets {:confirmed-at {:required true}}}}})

(def ^:private candidate
  {:name "candidate"
   :attributes {:handle {:type "string" :required true}}
   :unique [["handle"]]
   :path-key "handle"
   :machines {:email {:use "email-confirmation"}}})

(deftest one-type-one-machine
  (testing "the built-in types are entities, readable like any other (ADR 0021)"
    (is (every? (set (map :name (:body (call "GET" "/m")))) ["entity" "machine"]))
    (is (= "name" (get-in (call "GET" "/m/entity") [:body :definition :path-key]))))

  (testing "a named machine and a type that attaches it (ADR 0025)"
    (is (= 201 (:status (call "POST" "/s" :body email-confirmation))))
    (is (= 201 (:status (call "POST" "/m" :body candidate))))
    (is (= 409 (:status (call "POST" "/m" :body candidate))) "type names are unique"))

  (testing "a definition that breaks integrity rules is refused (ADR 0003)"
    (let [{:keys [status body]} (call "POST" "/m" :body (assoc candidate :name "other" :path-key "nope"))]
      (is (= 422 status))
      (is (seq (:problems body))))
    (is (= 422 (:status (call "POST" "/m" :body (assoc-in candidate [:attributes :circus] {:type "string"}))))
        "circus is a reserved field name: the system columns live there (ADR 0024)"))

  (let [{:keys [status body]} (call "POST" "/e/candidate"
                                    :body {:handle "jane" :email {:address "jane@example.com"}}
                                    :headers {"circus-actor" "agent-7"})
        id (:id body)]
    (testing "create: we mint a UUIDv7 and the machine starts in its initial state (ADR 0013, 0025)"
      (is (= 201 status))
      (is (= \7 (nth id 14)))
      (is (= "unconfirmed" (get-in body [:email :state]))))

    (testing "uniqueness at any instant of valid time (ADR 0013)"
      (is (= 409 (:status (call "POST" "/e/candidate" :body {:handle "jane" :email {:address "x@y.z"}})))))

    (testing "a path key may not look like a UUID (ADR 0022)"
      (is (= 422 (:status (call "POST" "/e/candidate" :body {:handle (str (random-uuid))
                                                             :email {:address "x@y.z"}})))))

    (testing "addressable by UUID or by path key (ADR 0022)"
      (is (= id (get-in (call "GET" (str "/e/candidate/" id)) [:body :id])))
      (is (= id (get-in (call "GET" "/e/candidate/jane") [:body :id]))))

    (testing "a state is not settable on create, and not patchable (ADR 0004)"
      (is (= 422 (:status (call "POST" "/e/candidate" :body {:handle "bob"
                                                             :email {:address "b@x.z" :state "confirmed"}}))))
      (is (= 422 (:status (call "PATCH" "/e/candidate/jane" :body {:email {:state "confirmed"}})))))

    (testing "a transition must set what it declares as required (ADR 0024)"
      (is (= 422 (:status (call "POST" "/e/candidate/jane/t/email/confirm" :body {})))))

    (testing "dry run validates and writes nothing"
      (let [{:keys [status body]} (call "POST" "/e/candidate/jane/t/email/confirm?dry-run=true"
                                        :body {:confirmed-at "2026-12-12T10:00:00Z"})]
        (is (= 200 status))
        (is (:dry-run body)))
      (is (= "unconfirmed" (get-in (call "GET" "/e/candidate/jane") [:body :email :state]))))

    (testing "transitions are addressed by field and name (ADR 0023)"
      (let [{:keys [status body]} (call "POST" "/e/candidate/jane/t/email/confirm"
                                        :body {:confirmed-at "2026-12-12T10:00:00Z"}
                                        :headers {"circus-actor" "agent-7"})]
        (is (= 200 status))
        (is (= "confirmed" (get-in body [:email :state])))
        (is (= "2026-12-12T10:00:00Z" (get-in body [:email :confirmed-at]))))
      (is (= 409 (:status (call "POST" "/e/candidate/jane/t/email/confirm"
                                :body {:confirmed-at "2026-12-12T11:00:00Z"})))
          "nothing leaves a terminal state"))

    (let [before-rename (str (Instant/now))]
      (testing "a path key resolves as of a point in valid time (ADR 0022)"
        (is (= 200 (:status (call "PATCH" "/e/candidate/jane" :body {:handle "jane-doe"}))))
        (is (= 404 (:status (call "GET" "/e/candidate/jane"))))
        (is (= id (get-in (call "GET" "/e/candidate/jane-doe") [:body :id])))
        (is (= "jane" (get-in (call "GET" (str "/e/candidate/jane?valid-at=" before-rename))
                              [:body :handle])))))

    (testing "history is read from the transaction history, with provenance (ADR 0015, 0024)"
      (let [{:keys [body]} (call "GET" "/e/candidate/jane-doe/history")]
        (is (= ["create" "transition" "update"] (map :op body)))
        (is (= [nil "email/confirm" nil] (map :transition body)))
        (is (= ["agent-7" "agent-7" "anonymous"] (map (comp :actor :provenance) body)))
        (is (every? :tx-id body)))))

  (testing "retiring is a breaking change, and freezes the type (ADR 0018)"
    (is (= 428 (:status (call "POST" "/m/candidate/t/status/retire"))))
    (is (= 200 (:status (call "POST" "/m/candidate/t/status/retire"
                              :headers {"circus-breaking" "acknowledged" "circus-reason" "demo"}))))
    (is (= 409 (:status (call "POST" "/e/candidate" :body {:handle "bob" :email {:address "b@x.z"}}))))
    (is (= 200 (:status (call "GET" "/e/candidate/jane-doe"))) "a frozen type is still readable")
    (is (= 200 (:status (call "POST" "/m/candidate/t/status/revive"))))
    (is (= 201 (:status (call "POST" "/e/candidate" :body {:handle "bob" :email {:address "b@x.z"}})))))

  (testing "the type's own history shows its retirement, with the reason as provenance"
    (let [{:keys [body]} (call "GET" "/m/candidate/history")]
      (is (= [nil "status/retire" "status/revive"] (map :transition body)))
      (is (= "demo" (get-in (second body) [:provenance :reason])))))

  (testing "a repeated Idempotency-Key returns the original result, and writes nothing (ADR 0013)"
    (let [first-try (call "POST" "/e/candidate" :body {:handle "kim" :email {:address "k@x.z"}}
                          :headers {"idempotency-key" "kim-signup-1"})
          retry (call "POST" "/e/candidate" :body {:handle "kim" :email {:address "k@x.z"}}
                      :headers {"idempotency-key" "kim-signup-1"})]
      (is (= 201 (:status first-try)))
      (is (= 201 (:status retry)) "not a 409 for the duplicate handle")
      (is (= (get-in first-try [:body :id]) (get-in retry [:body :id])))
      (is (= 1 (count (filter #(= "kim" (:handle %)) (:body (call "GET" "/e/candidate"))))))))

  (testing "errors are problem+json"
    (is (= 404 (:status (call "GET" "/e/nothing"))))
    (is (= 400 (:status (call "POST" "/e/candidate" :body "not json"))))))

(deftest changing-definitions
  (is (= 201 (:status (call "POST" "/m" :body {:name "opening"
                                               :attributes {:title {:type "string" :required true}}
                                               :machines {:status {:inline true
                                                                   :initial "draft"
                                                                   :states ["draft" "open" "closed"]
                                                                   :terminal ["closed"]
                                                                   :transitions {:publish {:from ["draft"]
                                                                                           :to "open"}
                                                                                 :close {:from ["open"]
                                                                                         :to "closed"}}}}}))))
  (let [id (get-in (call "POST" "/e/opening" :body {:title "Platform engineer"}) [:body :id])]
    (testing "a new optional attribute is additive and touches no entity (ADR 0005, 0024)"
      (let [{:keys [status body]} (call "PATCH" "/m/opening"
                                        :body {:attributes {:location {:type "string"}}})]
        (is (= 200 status))
        (is (= 0 (:migrated body)))
        (is (not-any? :breaking? (:changes body)))))

    (testing "a new required attribute with a default is materialised, in the same transaction"
      (is (= 1 (get-in (call "PATCH" "/m/opening?dry-run=true"
                             :body {:attributes {:remote {:type "boolean" :required true :default false}}})
                       [:body :migrated])))
      (is (not (contains? (:body (call "GET" (str "/e/opening/" id))) :remote)) "dry run wrote nothing")
      (let [{:keys [status body]} (call "PATCH" "/m/opening"
                                        :body {:attributes {:remote {:type "boolean" :required true
                                                                     :default false}}})
            definition-tx (:tx-id (last (:body (call "GET" "/m/opening/history"))))
            entity-history (:body (call "GET" (str "/e/opening/" id "/history")))]
        (is (= 200 status))
        (is (= 1 (:migrated body)))
        (is (false? (:remote (:body (call "GET" (str "/e/opening/" id))))))
        (is (= "migrate" (:op (last entity-history))))
        (is (= definition-tx (:tx-id (last entity-history))))))

    (testing "a new state and transition can be used straight away"
      (is (= 200 (:status (call "PATCH" "/m/opening"
                                :body {:machines {:status {:states ["draft" "open" "closed" "paused"]
                                                           :transitions {:pause {:from ["open"]
                                                                                 :to "paused"}}}}}))))
      (is (= 200 (:status (call "POST" (str "/e/opening/" id "/t/status/publish")))))
      (is (= "paused" (get-in (call "POST" (str "/e/opening/" id "/t/status/pause"))
                              [:body :status :state]))))

    (testing "removing a state needs a mapping for the entities in it (ADR 0005)"
      (let [breaking {"circus-breaking" "acknowledged" "circus-reason" "no more pausing"}
            change {:patch {:machines {:status {:states ["draft" "open" "closed"]
                                                :transitions {:pause nil}}}}}]
        (is (= 422 (:status (call "POST" "/m/opening/breaking-changes" :body change :headers breaking))))
        (let [change (assoc change :state-mappings {:status {:paused "open"}})
              dry (:body (call "POST" "/m/opening/breaking-changes" :body change :headers breaking))]
          (is (= 1 (:migrated dry)))
          (is (= 200 (:status (call "POST" "/m/opening/breaking-changes"
                                    :body (assoc change :confirm (:token dry)) :headers breaking))))
          (is (= "open" (get-in (call "GET" (str "/e/opening/" id)) [:body :status :state]))))))

    (testing "a breaking change is refused at PATCH, with the reasons"
      (let [{:keys [status body]} (call "PATCH" "/m/opening" :body {:attributes {:location nil}})]
        (is (= 409 status))
        (is (some :breaking? (:changes body)))))

    (testing "attaching a named machine starts every entity in its initial state"
      (is (= 201 (:status (call "POST" "/s" :body {:name "approval"
                                                   :initial "pending"
                                                   :states ["pending" "approved"]
                                                   :transitions {:approve {:from ["pending"]
                                                                           :to "approved"}}}))))
      (is (= 1 (get-in (call "PATCH" "/m/opening" :body {:machines {:approval {:use "approval"}}})
                       [:body :migrated])))
      (is (= "pending" (get-in (call "GET" (str "/e/opening/" id)) [:body :approval :state]))))

    (testing "an additive change to a named machine reaches every type that attaches it (ADR 0025)"
      (let [{:keys [body]} (call "PATCH" "/s/approval"
                                 :body {:attributes {:note {:type "string" :required true :default "none"}}})]
        (is (= 1 (:migrated body))))
      (is (= "none" (get-in (call "GET" (str "/e/opening/" id)) [:body :approval :note]))))))

(deftest batches
  (testing "mutually referencing types, and entities that refer to each other, in one batch (ADR 0017)"
    (let [{:keys [status body]}
          (call "POST" "/batch"
                :body {:ops [{:op "create" :type "entity"
                              :body {:name "team"
                                     :definition {:name "team"
                                                  :attributes {:title {:type "string" :required true}}
                                                  :references {:lead {:type "person" :cardinality "one"
                                                                      :ownership "associated"}}}}}
                             {:op "create" :type "entity"
                              :body {:name "person"
                                     :definition {:name "person"
                                                  :attributes {:handle {:type "string" :required true}}
                                                  :references {:team {:type "team" :cardinality "one"
                                                                      :ownership "associated"
                                                                      :required true}}}}}
                             {:op "create" :type "team" :$id "t" :body {:title "platform"}}
                             {:op "create" :type "person" :$id "p" :body {:handle "ada" :team "$t"}}]})
          [_ _ team person] (:results body)]
      (is (= 200 status))
      (is (= (:id team) (:team person)) "a temporary ID resolves to the minted UUID")
      (is (= [(:tx-id body)] (map :tx-id (:body (call "GET" (str "/e/person/" (:id person) "/history")))))
          "the whole batch is one transaction")))

  (testing "all or nothing: one bad operation and nothing is written"
    (let [{:keys [status]} (call "POST" "/batch"
                                 :body {:ops [{:op "create" :type "team" :body {:title "data"}}
                                              {:op "create" :type "person"
                                               :body {:handle "bob" :team (str (random-uuid))}}]})]
      (is (= 422 status) "a reference to nothing is refused")
      (is (not-any? #(= "data" (:title %)) (:body (call "GET" "/e/team"))))))

  (testing "an entity appears at most once in a batch, so each version is one operation"
    (is (= 422 (:status (call "POST" "/batch"
                              :body {:ops [{:op "create" :type "team" :$id "x" :body {:title "x"}}
                                           {:op "update" :type "team" :id "$x" :body {:title "y"}}]})))))

  (testing "dry run"
    (let [{:keys [status body]} (call "POST" "/batch?dry-run=true"
                                      :body {:ops [{:op "create" :type "team" :body {:title "ghost"}}]})]
      (is (= 200 status))
      (is (:dry-run body))
      (is (not-any? #(= "ghost" (:title %)) (:body (call "GET" "/e/team")))))))

(deftest history-feed
  (is (= 201 (:status (call "POST" "/m" :body {:name "ticket"
                                               :attributes {:code {:type "string" :required true}}
                                               :unique [["code"]]
                                               :path-key "code"
                                               :machines {:status {:inline true :initial "new"
                                                                   :states ["new" "done"]
                                                                   :transitions {:finish {:from ["new"]
                                                                                          :to "done"}}}}}))))
  (testing "a path key may not be a route segment"
    (is (= 422 (:status (call "POST" "/e/ticket" :body {:code "history"})))))
  (call "POST" "/e/ticket" :body {:code "t-1"})
  (call "POST" "/e/ticket" :body {:code "t-2"})
  (let [first-page (call-raw "GET" "/e/ticket/history")
        cursor (some-> (.firstValue (.headers first-page) "circus-next") (.orElse nil))
        changes (json/read-value (.body first-page) json/keyword-keys-object-mapper)]
    (testing "a type's feed: every change, oldest first, with a cursor (ADR 0015)"
      (is (= [["create" "t-1"] ["create" "t-2"]] (map (juxt :op (comp :code :entity)) changes)))
      (is (every? #(= "ticket" (:type %)) changes))
      (is cursor))

    (testing "after the cursor: only what is new"
      (is (= [] (:body (call "GET" (str "/e/ticket/history?after=" cursor)))))
      (call "POST" "/e/ticket/t-1/t/status/finish")
      (is (= ["status/finish"]
             (map :transition (:body (call "GET" (str "/e/ticket/history?after=" cursor))))))
      (is (= ["status/finish"]
             (map :transition (:body (call "GET" (str "/history?transition=status/finish&after=" cursor)))))
          "the global feed, filtered"))

    (testing "definition changes are in the global feed too: they are entities (ADR 0021)"
      (is (some #(= "ticket" (get-in % [:entity :name])) (:body (call "GET" "/history?type=entity")))))

    (testing "long-poll returns as soon as something commits"
      (let [now (some-> (.firstValue (.headers (call-raw "GET" (str "/history?after=" cursor))) "circus-next")
                        (.orElse nil))
            started (System/nanoTime)
            waiting (future (call "GET" (str "/e/ticket/history?wait=20&after=" now)))]
        (Thread/sleep 300)
        (call "POST" "/e/ticket" :body {:code "t-3"})
        (is (= ["t-3"] (map (comp :code :entity) (:body (deref waiting 10000 nil)))))
        (is (< (/ (- (System/nanoTime) started) 1e9) 10))))

    (testing "SSE: the same feed, held open"
      (let [now (some-> (.firstValue (.headers (call-raw "GET" "/history?after=0")) "circus-next")
                        (.orElse nil))
            lines (java.util.concurrent.LinkedBlockingQueue.)
            request (-> (HttpRequest/newBuilder (URI. (str *base* "/e/ticket/history?after=" now)))
                        (.header "accept" "text/event-stream")
                        (.build))
            response (.sendAsync client request (HttpResponse$BodyHandlers/ofLines))]
        (future (.forEach ^java.util.stream.Stream (.body ^java.net.http.HttpResponse @response)
                          (reify java.util.function.Consumer (accept [_ line] (.put lines line)))))
        (Thread/sleep 300)
        (call "POST" "/e/ticket" :body {:code "t-4"})
        (let [data (loop [n 0]
                     (let [line (.poll lines 10 TimeUnit/SECONDS)]
                       (cond
                         (nil? line) nil
                         (.startsWith ^String line "data: ") (subs line 6)
                         (< n 20) (recur (inc n)))))]
          (is (= "t-4" (get-in (json/read-value data json/keyword-keys-object-mapper) [:entity :code]))))
        (.cancel response true)))))

(defn- rpc
  "One MCP JSON-RPC call. Returns the result, or the error."
  [id method params]
  (let [{:keys [status body]} (call "POST" "/mcp"
                                    :body {:jsonrpc "2.0" :id id :method method :params params})]
    (is (= 200 status))
    (or (:result body) (:error body))))

(defn- tool
  "Calls an MCP tool. Returns `[error? value]` with the tool's JSON text parsed."
  [tool-name args]
  (let [{:keys [content isError]} (rpc 1 "tools/call" {:name tool-name :arguments args})]
    [(boolean isError) (json/read-value (:text (first content)) json/keyword-keys-object-mapper)]))

(deftest mcp-session
  (testing "the handshake (ADR 0011)"
    (is (string? (:protocolVersion (rpc 1 "initialize" {:protocolVersion "2025-06-18" :capabilities {}
                                                        :clientInfo {:name "test" :version "0"}}))))
    (is (= 202 (:status (call-raw-post "/mcp" {:jsonrpc "2.0" :method "notifications/initialized"})))))

  (testing "a fixed set of generic tools, and the skills as a resource"
    (is (every? (set (map :name (:tools (rpc 2 "tools/list" {})))) ["create" "transition" "batch" "history"]))
    (is (re-find #"Modelling" (get-in (rpc 3 "resources/read" {:uri "circus://skills/modelling"})
                                      [:contents 0 :text]))))

  (testing "an agent defines a type and uses it, through the same rules"
    (is (= [false "note"]
           (update (tool "create" {:type "entity"
                                   :body {:name "note"
                                          :definition {:name "note"
                                                       :attributes {:text {:type "string" :required true}}
                                                       :machines {:status {:inline true :initial "draft"
                                                                           :states ["draft" "final"]
                                                                           :transitions
                                                                           {:finalise {:from ["draft"]
                                                                                       :to "final"}}}}}}})
                   1 :name)))
    (is (some #{"circus://types/note"} (map :uri (:resources (rpc 4 "resources/list" {})))))
    (let [[_ {:keys [id]}] (tool "create" {:type "note" :body {:text "hello"}})]
      (is (= [false "final"] (update (tool "transition" {:type "note" :id id :field "status"
                                                         :transition "finalise"})
                                     1 (comp :state :status))))
      (let [[error? problem] (tool "transition" {:type "note" :id id :field "status" :transition "finalise"})]
        (is error? "a refused write is a tool error, with the reason")
        (is (re-find #"cannot leave final" (:title problem))))
      (is (= ["mcp" "mcp"]
             (map (comp :actor :provenance) (second (tool "history" {:type "note" :id id}))))))))
