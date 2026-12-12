(ns the-circus.http
  "The HTTP boundary. Routes, JSON in and out, and the mapping from `ex-info` types to
  `application/problem+json`. Nothing else catches exceptions to translate them.

  `/m/{type}` and `/s/{machine}` are routes onto `/e/entity/{type}` and
  `/e/machine/{machine}` (ADR 0021, 0025); there is one set of handlers."
  (:require [clojure.string :as str]
            [integrant.core :as ig]
            [jsonista.core :as json]
            [org.httpkit.server :as http-kit]
            [reitit.ring :as ring]
            [the-circus.compile :as compile]
            [the-circus.feed :as feed]
            [the-circus.mcp :as mcp]
            [the-circus.ops :as ops]
            [the-circus.registry :as registry]
            [the-circus.resolve :as resolve]
            [the-circus.transform :as transform]
            [the-circus.writer :as writer])
  (:import [java.net URLDecoder]
           [java.nio.charset StandardCharsets]
           [java.time Instant LocalDate]
           [java.util UUID]))

(def ^:private mapper
  (json/object-mapper
   {:decode-key-fn true
    :encoders {Instant (fn [x ^com.fasterxml.jackson.core.JsonGenerator gen] (.writeString gen (str x)))
               LocalDate (fn [x ^com.fasterxml.jackson.core.JsonGenerator gen] (.writeString gen (str x)))}}))

(defn- json-response
  [status body]
  {:status status
   :headers {"content-type" "application/json"}
   :body (json/write-value-as-string body mapper)})

(def ^:private problem-status
  {::resolve/not-found 404
   ::ops/invalid 422
   ::ops/illegal-transition 409
   ::writer/conflict 409
   ::writer/frozen 409
   ::writer/breaking-change 409
   ::writer/guard-failed 409
   ::writer/non-conforming 409
   ::writer/stale-dry-run 409
   ::writer/erased 409
   ::writer/reason-required 428
   ::transform/invalid 422
   ::writer/breaking-not-acknowledged 428
   ::writer/not-implemented 501
   ::bad-request 400})

(defn- problem
  [status title data]
  {:status status
   :headers {"content-type" "application/problem+json"}
   :body (json/write-value-as-string
          (merge {:type (some-> (:type data) str (subs 1)) :title title :status status}
                 (dissoc data :type))
          mapper)})

(defn- wrap-problems
  [handler]
  (fn [request]
    (try
      (handler request)
      (catch clojure.lang.ExceptionInfo e
        (if-let [status (problem-status (:type (ex-data e)))]
          (problem status (ex-message e) (ex-data e))
          (throw e))))))

(defn- query-params
  [{:keys [query-string]}]
  (into {}
        (for [pair (some-> query-string (str/split #"&"))
              :let [[k v] (str/split pair #"=" 2)]]
          [(keyword (URLDecoder/decode ^String k StandardCharsets/UTF_8))
           (some-> v (URLDecoder/decode StandardCharsets/UTF_8))])))

(defn- body
  [request]
  (if-let [in (:body request)]
    (let [parsed (try (json/read-value in mapper)
                      (catch Exception _
                        (throw (ex-info "the body is not JSON" {:type ::bad-request}))))]
      (if (map? parsed)
        parsed
        (throw (ex-info "the body must be a JSON object" {:type ::bad-request}))))
    {}))

(defn- valid-at
  [request]
  (when-let [v (:valid-at (query-params request))]
    (try (Instant/parse v)
         (catch Exception _ (throw (ex-info "valid-at must be an ISO instant" {:type ::bad-request}))))))

(defn- provenance
  [{:keys [headers]}]
  {:actor (get headers "circus-actor" "anonymous")
   :reason (get headers "circus-reason")
   :idempotency-key (get headers "idempotency-key")
   :request-id (str (UUID/randomUUID))})

(defn- compiled
  [registry type-name]
  (or (registry/compiled-type registry type-name)
      (throw (ex-info (str "no entity type " type-name) {:type ::resolve/not-found}))))

(defn- render
  [{:keys [id entity] :as result}]
  (merge (assoc entity :id id)
         (select-keys result [:changes :migrated :checked :non-conforming :samples :token])))

(defn- write
  [{:keys [writer]} request op type-name & {:as more}]
  (let [result (writer/write! writer (merge {:type type-name
                                             :op op
                                             :body (if (contains? more :body) (:body more) (body request))
                                             :dry-run? (= "true" (:dry-run (query-params request)))
                                             :provenance (provenance request)
                                             :breaking? (= "acknowledged"
                                                           (get-in request [:headers "circus-breaking"]))}
                                            more))]
    (cond-> (json-response (if (and (= :create op) (not (:dry-run result))) 201 200)
                           (cond-> (render result) (:dry-run result) (assoc :dry-run true)))
      (:replayed result) (assoc-in [:headers "circus-replayed"] "true"))))

(defn- batch
  [{:keys [writer]} request]
  (let [{:keys [ops]} (body request)
        keywordise #(cond-> % (string? %) keyword)
        results (writer/write-batch!
                 writer
                 {:ops (for [op ops]
                         (-> op
                             (update :op keywordise)
                             (cond-> (:field op) (update :field keywordise)
                                     (:transition op) (update :transition keywordise))))
                  :dry-run? (= "true" (:dry-run (query-params request)))
                  :provenance (provenance request)
                  :breaking? (= "acknowledged" (get-in request [:headers "circus-breaking"]))})]
    (json-response 200 {:tx-id (:tx-id (first results))
                        :dry-run (boolean (:dry-run (first results)))
                        :results (mapv render results)})))

(defn- mcp-route
  "MCP's HTTP transport: one JSON-RPC message (or an array of them) per POST, answered
  as JSON. There is no server-initiated stream."
  [deps request]
  (let [actor (get-in request [:headers "circus-actor"] "mcp")
        message (try (json/read-value (:body request) mapper)
                     (catch Exception _ (throw (ex-info "the body is not JSON" {:type ::bad-request}))))
        responses (if (sequential? message)
                    (keep #(mcp/handle deps actor %) message)
                    (mcp/handle deps actor message))]
    (if (or (nil? responses) (and (sequential? responses) (empty? responses)))
      {:status 202 :body ""}
      {:status 200 :headers {"content-type" "application/json"} :body (mcp/encode responses)})))

(defn- list-entities
  [{:keys [node registry]} request type-name]
  (let [c (compiled registry type-name)]
    (json-response 200 (for [row (resolve/rows node c {} {:valid-at (valid-at request)})]
                         (render (ops/->entity c row))))))

(defn- non-conforming
  "The worklist after a breaking change: every current entity of the type that does not
  conform to its definition, with why. Computed on read; nothing is stored (ADR 0024)."
  [{:keys [node registry]} type-name]
  (let [c (compiled registry type-name)]
    (json-response 200 (for [row (resolve/rows node c {} {})
                             :let [{:keys [id entity circus]} (ops/->entity c row)
                                   problems (when-not (:erased circus) (compile/problems c entity))]
                             :when problems]
                         {:id id :problems problems}))))

(defn- read-entity
  [{:keys [node registry]} request type-name segment]
  (let [c (compiled registry type-name)
        opts {:valid-at (valid-at request)}
        id (resolve/id node c segment opts)]
    (if-let [found (resolve/entity node c id opts)]
      (json-response 200 (render found))
      (throw (ex-info (str "no " type-name " " segment) {:type ::resolve/not-found})))))

(defn- long-param
  [request k]
  (when-let [v (get (query-params request) k)]
    (or (parse-long v) (throw (ex-info (str (name k) " must be a number") {:type ::bad-request})))))

(defn- history
  [{:keys [node registry]} request type-name segment]
  (let [c (compiled registry type-name)]
    (json-response 200 (feed/entity-history node c (resolve/id node c segment {})
                                            {:after (long-param request :after)}))))

(defn- csv-set [v] (when v (set (str/split v #","))))

(defn- feed-filters
  "Filters from query parameters. With `machine`, `transition` names transitions of that
  machine wherever it is attached; without, it is `field/transition`."
  [registry params]
  (let [machine (:machine params)]
    (cond-> {:ops (csv-set (:op params))}
      (not machine) (assoc :transitions (csv-set (:transition params)))
      machine (assoc :transition-names (csv-set (:transition params))
                     :fields-by-type (into {} (for [c (registry/compiled-types registry)]
                                                [(:name c) (set (for [[f a] (get-in c [:definition :machines])
                                                                      :when (= machine (:use a))]
                                                                  (name f)))]))))))

(defn- feed-page
  "The next page of changes after `after` for `types`, filtered. `{:changes :next}`."
  [{:keys [node registry]} types params after]
  (let [{:keys [changes next]} (feed/changes node types {:after after})
        filters (feed-filters registry params)]
    {:changes (filterv #(feed/matches? filters %) changes)
     :next (or next after)}))

(def ^:private keepalive-ms 15000)

(defn- event-stream
  "SSE: the same feed query, held open (ADR 0015). Resumes from `Last-Event-ID`."
  [{:keys [writer] :as deps} request types]
  (let [params (query-params request)
        start (or (some-> (get-in request [:headers "last-event-id"]) parse-long)
                  (long-param request :after))]
    (http-kit/as-channel
     request
     {:on-open
      (fn [ch]
        (http-kit/send! ch {:status 200 :headers {"content-type" "text/event-stream"
                                                  "cache-control" "no-cache"}} false)
        (Thread/startVirtualThread
         (fn []
           (loop [cursor start]
             (when (http-kit/open? ch)
               (let [seen (writer/commit-count writer)
                     {:keys [changes next]} (feed-page deps types params cursor)]
                 (doseq [c changes]
                   (http-kit/send! ch (str "id: " (:tx-id c) "\nevent: change\ndata: "
                                           (json/write-value-as-string c mapper) "\n\n")
                                   false))
                 (when (= next cursor)
                   (when-not (writer/await-commit writer seen keepalive-ms)
                     (http-kit/send! ch ": keepalive\n\n" false)))
                 (recur next)))))))})))

(defn- feed
  "GET on a type or global history: a page of changes as JSON, the cursor in
  `Circus-Next`; `?wait=` seconds long-polls for the first change; `Accept:
  text/event-stream` streams."
  [{:keys [writer] :as deps} request types]
  (if (some-> (get-in request [:headers "accept"]) (str/includes? "text/event-stream"))
    (event-stream deps request types)
    (let [params (query-params request)
          after (long-param request :after)
          wait (some-> (long-param request :wait) (min 60))
          seen (writer/commit-count writer)
          page (feed-page deps types params after)
          {:keys [changes next]} (if (and wait (empty? (:changes page)) (= after (:next page))
                                          (writer/await-commit writer seen (* 1000 wait)))
                                   (feed-page deps types params after)
                                   page)]
      (assoc-in (json-response 200 changes) [:headers "circus-next"] (some-> next str)))))

(defn- type-feed
  [{:keys [registry] :as deps} request type-name]
  (feed deps request [(compiled registry type-name)]))

(defn- global-feed
  [{:keys [registry] :as deps} request]
  (let [names (csv-set (:type (query-params request)))]
    (feed deps request (if names
                         (map #(compiled registry %) names)
                         (registry/compiled-types registry)))))

(defn- transition-route
  [deps type-name segment {:keys [field transition]} request]
  (write deps request :transition type-name
         :id segment :field (keyword field) :transition (keyword transition)))

(defn- routes
  [deps]
  (let [p :path-params
        definition-routes
        (fn [prefix type-name]
          [[prefix {:get #(list-entities deps % type-name)
                    ;; The body is the definition; the row wraps it (ADR 0021).
                    :post #(let [definition (body %)]
                             (write deps % :create type-name
                                    :body {:name (:name definition) :definition definition}))}]
           [(str prefix "/:name") {:get #(read-entity deps % type-name (get-in % [p :name]))
                                   ;; A merge patch of the definition (ADR 0005).
                                   :patch #(write deps % :update type-name
                                                  :id (get-in % [p :name]) :body {:definition (body %)})}]
           [(str prefix "/:name/history") {:get #(history deps % type-name (get-in % [p :name]))}]
           ;; A dry run unless the body carries the token the dry run returned (ADR 0005).
           [(str prefix "/:name/breaking-changes")
            {:post #(write deps % :break type-name :id (get-in % [p :name]))}]
           [(str prefix "/:name/t/:field/:transition")
            {:post #(transition-route deps type-name (get-in % [p :name]) (p %) %)}]])]
    (concat
     (definition-routes "/m" "entity")
     (definition-routes "/s" "machine")
     [["/batch" {:post #(batch deps %)}]
      ["/mcp" {:post #(mcp-route deps %)
               :get (fn [_] (problem 405 "no server-initiated stream; POST JSON-RPC" {}))}]
      ["/e/:type" {:get #(list-entities deps % (get-in % [p :type]))
                   :post #(write deps % :create (get-in % [p :type]))}]
      ["/history" {:get #(global-feed deps %)}]
      ["/e/:type/history" {:get #(type-feed deps % (get-in % [p :type]))}]
      ["/e/:type/non-conforming" {:get #(non-conforming deps (get-in % [p :type]))}]
      ["/e/:type/:id" {:get #(read-entity deps % (get-in % [p :type]) (get-in % [p :id]))
                       :patch #(write deps % :update (get-in % [p :type]) :id (get-in % [p :id]))}]
      ["/e/:type/:id/history" {:get #(history deps % (get-in % [p :type]) (get-in % [p :id]))}]
      ["/e/:type/:id/erase" {:post #(write deps % :erase (get-in % [p :type]) :id (get-in % [p :id]))}]
      ["/e/:type/:id/repair" {:post #(write deps % :repair (get-in % [p :type]) :id (get-in % [p :id]))}]
      ["/e/:type/:id/t/:field/:transition"
       {:post #(transition-route deps (get-in % [p :type]) (get-in % [p :id]) (p %) %)}]])))

(defn handler
  "The Ring handler for the whole API, given its dependencies `{:node :registry :writer}`."
  [deps]
  (wrap-problems
   (ring/ring-handler
    (ring/router (vec (routes deps)) {:conflicts nil})
    (fn [_] (problem 404 "no such route" {}))
    {:inject-match? false :inject-router? false})))

(defn port
  "The port a running `server` is listening on."
  [server]
  (http-kit/server-port (:server server)))

(defmethod ig/init-key ::server [_ {:keys [port] :as deps}]
  {:server (http-kit/run-server (handler (dissoc deps :port))
                                ;; The batch safety limit (ADR 0017).
                                {:port port :legacy-return-value? false :max-body (* 100 1024 1024)})})

(defmethod ig/halt-key! ::server [_ {:keys [server]}]
  @(http-kit/server-stop! server))
