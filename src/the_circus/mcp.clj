(ns the-circus.mcp
  "MCP over HTTP (JSON-RPC 2.0, answered as JSON). A fixed set of generic tools that
  take an entity type; each type's and machine's definition is a resource, and so are
  the skills that teach the idioms (ADR 0004, 0011). Tools call the same writer and
  readers as the HTTP API: there is one set of rules."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]
            [the-circus.compile :as compile]
            [the-circus.feed :as feed]
            [the-circus.ops :as ops]
            [the-circus.registry :as registry]
            [the-circus.resolve :as resolve]
            [the-circus.writer :as writer])
  (:import [java.time Instant LocalDate]
           [java.util UUID]))

(def ^:private protocol-version "2025-06-18")

(def ^:private mapper
  (json/object-mapper
   {:decode-key-fn true
    :encoders {Instant (fn [x ^com.fasterxml.jackson.core.JsonGenerator gen] (.writeString gen (str x)))
               LocalDate (fn [x ^com.fasterxml.jackson.core.JsonGenerator gen] (.writeString gen (str x)))}}))

(def ^:private skills
  {"modelling" {:name "Modelling in the-circus"
                :description "Read first: how to model data and change it here."
                :path "skills/modelling.md"}})

(defn- schema
  [properties required]
  {:type "object" :properties properties :required required})

(def ^:private s {:type "string"})
(def ^:private o {:type "object"})

(def ^:private tools
  [{:name "list_types" :description "Names of every entity type." :inputSchema (schema {} [])}
   {:name "describe_type" :description "An entity type's definition. Read it before writing."
    :inputSchema (schema {:type s} ["type"])}
   {:name "describe_machine" :description "A named state machine's definition."
    :inputSchema (schema {:machine s} ["machine"])}
   {:name "query" :description "Current entities of a type, optionally filtered by equality on attributes."
    :inputSchema (schema {:type s :where o :valid_at s} ["type"])}
   {:name "get" :description "One entity, by UUID or path key, optionally as of a valid time."
    :inputSchema (schema {:type s :id s :valid_at s} ["type" "id"])}
   {:name "create" :description "Create an entity. Machine states start at their initial state."
    :inputSchema (schema {:type s :body o :dry_run {:type "boolean"}} ["type" "body"])}
   {:name "update"
    :description "Merge-patch an entity's attributes. Machine instances change only by transition."
    :inputSchema (schema {:type s :id s :body o :dry_run {:type "boolean"}} ["type" "id" "body"])}
   {:name "transition" :description "Fire a named transition of the machine attached at field."
    :inputSchema (schema {:type s :id s :field s :transition s :body o :dry_run {:type "boolean"}}
                         ["type" "id" "field" "transition"])}
   {:name "repair" :description "Fix an entity a breaking change left invalid (see non_conforming)."
    :inputSchema (schema {:type s :id s :body o} ["type" "id" "body"])}
   {:name "erase"
    :description "Erase an entity's sensitive attributes from all of its history. Needs a reason."
    :inputSchema (schema {:type s :id s :reason s} ["type" "id" "reason"])}
   {:name "batch"
    :description "Several operations, all or nothing. Declare $id on a create; refer to \"$name\"."
    :inputSchema (schema {:ops {:type "array" :items o} :dry_run {:type "boolean"}} ["ops"])}
   {:name "history" :description "Every version of an entity, with operation, transition and provenance."
    :inputSchema (schema {:type s :id s} ["type" "id"])}
   {:name "changes" :description "Changes across types after a transaction ID; returns the next cursor."
    :inputSchema (schema {:after {:type "integer"} :types {:type "array" :items s}} [])}
   {:name "propose_change" :description "Additive change to a type or machine definition (a merge patch)."
    :inputSchema (schema {:type s :machine s :patch o :dry_run {:type "boolean"}} ["patch"])}
   {:name "breaking_change"
    :description (str "Breaking change to a definition. Without confirm it is a dry run that returns "
                      "a token; send again with confirm=token and a reason to apply.")
    :inputSchema (schema {:type s :machine s :patch o :transform s :state_mappings o :confirm s :reason s}
                         ["patch" "reason"])}
   {:name "non_conforming" :description "Entities of a type that do not conform after a breaking change."
    :inputSchema (schema {:type s} ["type"])}])

(defn- compiled
  [registry type-name]
  (or (registry/compiled-type registry type-name)
      (throw (ex-info (str "no entity type " type-name) {:type ::resolve/not-found}))))

(defn- render [{:keys [id entity] :as result}]
  (merge (assoc entity :id id) (select-keys result [:changes :migrated :checked :non-conforming :samples
                                                    :token :dry-run])))

(defn- instant [v] (some-> v Instant/parse))

(defn- definition-target
  "The built-in type and row a definition change addresses: a type or a machine."
  [{:keys [type machine]}]
  (if machine ["machine" machine] ["entity" type]))

(defn- call-tool
  [{:keys [node registry writer]} actor tool args]
  (let [provenance {:actor actor :request-id (str (UUID/randomUUID)) :reason (:reason args)}
        write #(writer/write! writer (merge {:provenance provenance :dry-run? (boolean (:dry_run args))} %))
        kw #(some-> % keyword)]
    (case tool
      "list_types" (sort (registry/type-names registry))
      "describe_type" (:definition (compiled registry (:type args)))
      "describe_machine" (or (get (registry/machine-definitions registry) (:machine args))
                             (throw (ex-info (str "no machine " (:machine args))
                                             {:type ::resolve/not-found})))
      "query" (let [c (compiled registry (:type args))]
                (for [row (resolve/rows node c (or (:where args) {}) {:valid-at (instant (:valid_at args))})]
                  (render (ops/->entity c row))))
      "get" (let [c (compiled registry (:type args))
                  opts {:valid-at (instant (:valid_at args))}]
              (or (some-> (resolve/entity node c (resolve/id node c (:id args) opts) opts) render)
                  (throw (ex-info "not found" {:type ::resolve/not-found}))))
      "create" (render (write {:type (:type args) :op :create :body (:body args)}))
      "update" (render (write {:type (:type args) :op :update :id (:id args) :body (:body args)}))
      "transition" (render (write {:type (:type args) :op :transition :id (:id args)
                                   :field (kw (:field args)) :transition (kw (:transition args))
                                   :body (or (:body args) {})}))
      "repair" (render (write {:type (:type args) :op :repair :id (:id args) :body (:body args)}))
      "erase" (render (write {:type (:type args) :op :erase :id (:id args)}))
      "batch" (mapv render (writer/write-batch!
                            writer
                            {:ops (for [op (:ops args)]
                                    (cond-> (update op :op kw)
                                      (:field op) (update :field kw)
                                      (:transition op) (update :transition kw)))
                             :dry-run? (boolean (:dry_run args))
                             :provenance provenance}))
      "history" (let [c (compiled registry (:type args))]
                  (feed/entity-history node c (resolve/id node c (:id args) {}) {}))
      "changes" (feed/changes node (if (seq (:types args))
                                     (map #(compiled registry %) (:types args))
                                     (registry/compiled-types registry))
                              {:after (:after args)})
      "propose_change" (let [[t n] (definition-target args)]
                         (render (write {:type t :op :update :id n :body {:definition (:patch args)}})))
      "breaking_change" (let [[t n] (definition-target args)
                              mapping-key (if (= "machine" t) :state-mapping :state-mappings)
                              body (cond-> (select-keys args [:patch :transform :confirm])
                                     (:state_mappings args) (assoc mapping-key (:state_mappings args)))]
                          (render (writer/write! writer {:type t :op :break :id n :provenance provenance
                                                         :breaking? true :body body})))
      "non_conforming" (let [c (compiled registry (:type args))]
                         (for [row (resolve/rows node c {} {})
                               :let [{:keys [id entity circus]} (ops/->entity c row)
                                     problems (when-not (:erased circus) (compile/problems c entity))]
                               :when problems]
                           {:id id :problems problems}))
      (throw (ex-info (str "no tool " tool) {:type ::unknown-tool})))))

(defn- text [value] {:content [{:type "text" :text (json/write-value-as-string value mapper)}]})

(defn- resources
  [registry]
  (concat
   (for [[k {:keys [name description path]}] skills]
     {:uri (str "circus://skills/" k) :name name :description description :mimeType "text/markdown"
      :path path})
   (for [n (sort (registry/type-names registry))]
     {:uri (str "circus://types/" n) :name n :mimeType "application/json"})
   (for [n (sort (keys (registry/machine-definitions registry)))]
     {:uri (str "circus://machines/" n) :name n :mimeType "application/json"})))

(defn- read-resource
  [registry uri]
  (let [[_ kind n] (re-matches #"circus://([a-z]+)/(.+)" uri)
        body (case kind
               "skills" (some-> (get skills n) :path io/resource slurp)
               "types" (some-> (registry/compiled-type registry n) :definition
                               (json/write-value-as-string mapper))
               "machines" (some-> (get (registry/machine-definitions registry) n)
                                  (json/write-value-as-string mapper))
               nil)]
    (when-not body
      (throw (ex-info (str "no resource " uri) {:type ::resolve/not-found})))
    {:contents [{:uri uri
                 :mimeType (if (= "skills" kind) "text/markdown" "application/json")
                 :text body}]}))

(defn- dispatch
  [{:keys [registry] :as deps} actor {:keys [method params]}]
  (case method
    "initialize" {:protocolVersion protocol-version
                  :capabilities {:tools {} :resources {}}
                  :serverInfo {:name "the-circus" :version "0.1.0"}
                  :instructions "Read circus://skills/modelling before you start."}
    "ping" {}
    "tools/list" {:tools tools}
    "tools/call" (try
                   (text (call-tool deps actor (:name params) (or (:arguments params) {})))
                   (catch clojure.lang.ExceptionInfo e
                     (if (:type (ex-data e))
                       (assoc (text (merge {:title (ex-message e)} (dissoc (ex-data e) :type)
                                           {:type (str (:type (ex-data e)))}))
                              :isError true)
                       (throw e))))
    "resources/list" {:resources (map #(dissoc % :path) (resources registry))}
    "resources/read" (read-resource registry (:uri params))
    (throw (ex-info (str "method not found: " method) {:type ::method-not-found}))))

(defn handle
  "Handles one JSON-RPC `message`. Returns the response message, or nil for a
  notification."
  [deps actor {:keys [id] :as message}]
  ;; Notifications (`notifications/initialized`) carry no id and need no answer.
  (when (some? id)
    (try
      {:jsonrpc "2.0" :id id :result (dispatch deps actor message)}
      (catch clojure.lang.ExceptionInfo e
        {:jsonrpc "2.0" :id id
         :error {:code (if (= ::method-not-found (:type (ex-data e))) -32601 -32602)
                 :message (ex-message e)}}))))

(defn encode
  "JSON for an MCP response."
  [response]
  (json/write-value-as-string response mapper))
