(ns the-circus.transform
  "JSONata transformations for breaking changes (ADR 0006). An expression maps one entity,
  in its JSON form, to its new shape. It runs with a time limit and a stack limit, and no
  other code is accepted from callers."
  (:require [jsonista.core :as json])
  (:import [com.dashjoin.jsonata Jsonata Jsonata$Options]
           [java.time Instant LocalDate]))

(def ^:private mapper
  (json/object-mapper
   {:encoders {Instant (fn [x ^com.fasterxml.jackson.core.JsonGenerator gen] (.writeString gen (str x)))
               LocalDate (fn [x ^com.fasterxml.jackson.core.JsonGenerator gen] (.writeString gen (str x)))}}))

(def ^:private read-mapper (json/object-mapper {:decode-key-fn true}))

(def ^:private timeout-ms 1000)
(def ^:private max-stack 200)

(defn compile-expression
  "Compiles JSONata `expression`. Returns a function from a nested-form entity to its
  transformed nested form. Throws `::invalid` if the expression does not parse."
  [^String expression]
  (let [options (doto (Jsonata$Options.)
                  (-> .-timeout (set! (long timeout-ms)))
                  (-> .-stack (set! (int max-stack))))
        jsonata (try (Jsonata/jsonata expression options)
                     (catch Exception e
                       (throw (ex-info (str "the transformation does not parse: " (ex-message e))
                                       {:type ::invalid}))))]
    (fn [entity]
      (let [input (json/read-value (json/write-value-as-string entity mapper))
            output (try (.evaluate ^Jsonata jsonata input)
                        (catch Exception e
                          (throw (ex-info (str "the transformation failed: " (ex-message e))
                                          {:type ::invalid}))))]
        (when-not (instance? java.util.Map output)
          (throw (ex-info "the transformation must produce an object" {:type ::invalid})))
        (json/read-value (json/write-value-as-string output) read-mapper)))))
