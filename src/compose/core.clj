(ns compose.core
  "The two definitions of compose-clj.

  `defeffect` defines one external capability: a database query, a clock read,
  an HTTP request. `defcontract` defines a function with guarantees: Malli input
  and output schemas plus `:ensures` postconditions.

  Both expand into an ordinary `defn` whose `:malli/schema` metadata is a Malli
  function schema, so Malli instrumentation and tooling work unchanged. Both have
  the shape of `defn` with an attribute map, so clj-kondo lints them as `defn`."
  (:require
    [malli.core :as malli]))


(def ^:private schema-keys #{:input :output :ensures})


(defn- fail
  [message data]
  (throw (ex-info message (assoc data :error/type :compose/invalid-definition))))


(defn- parse-definition
  [kind definition-name body]
  (let [definition (symbol (str *ns*) (str definition-name))
        [documentation [options arguments & function-body]] (if (string? (first body))
                                                              [(first body) (rest body)]
                                                              [nil body])]
    (cond
      (not (simple-symbol? definition-name))
      (fail (str kind " requires a simple symbol name") {:compose/definition definition-name})

      (not (map? options))
      (fail (str kind " " definition " requires an option map before its argument vector")
            {:compose/definition definition})

      (not (and (contains? options :input) (contains? options :output)))
      (fail (str kind " " definition " requires :input and :output schemas")
            {:compose/definition definition})

      (and (= "defeffect" kind) (contains? options :ensures))
      (fail (str "defeffect " definition " cannot declare :ensures; effects are replaced by generated values in checks")
            {:compose/definition definition})

      (not (vector? arguments))
      (fail (str kind " " definition " requires one argument vector; multi-arity definitions are not supported")
            {:compose/definition definition})

      :else
      {:definition/symbol definition
       :definition/name definition-name
       :definition/documentation documentation
       :definition/options options
       :definition/arguments arguments
       :definition/body function-body})))


(defn- ensure-form
  [ensure]
  (if (symbol? ensure) (list 'var ensure) ensure))


(defn- ensures-guard
  [ensures]
  [:fn {:error/message "a postcondition in :ensures failed"}
   (fn [[arguments output]]
     (every? #(% arguments output) ensures))])


(defn function-schema
  "The compiled Malli function schema of a definition. Called by `defeffect` and
  `defcontract` when the definition loads, so an invalid schema fails at load
  time with the definition's name."
  [definition input output ensures]
  (let [schema (try
                 (malli/schema (cond-> [:=> input output]
                                 (seq ensures) (conj (ensures-guard ensures))))
                 (catch Exception exception
                   (throw (ex-info (str definition " has an invalid schema: " (ex-message exception))
                                   {:error/type :compose/invalid-schema
                                    :compose/definition definition}
                                   exception))))]
    (when-not (#{:cat :catn} (malli/type (first (malli/children schema))))
      (throw (ex-info (str definition " requires :input to be a Malli :cat or :catn schema of its arguments")
                      {:error/type :compose/invalid-schema
                       :compose/definition definition})))
    schema))


(defn- expand
  [kind definition]
  (let [options (:definition/options definition)
        ensures (mapv ensure-form (:ensures options))]
    `(defn ~(:definition/name definition)
       ~@(when-let [documentation (:definition/documentation definition)] [documentation])
       ~(merge (apply dissoc options schema-keys)
               {:compose/kind kind
                :compose/ensures ensures
                :malli/schema `(function-schema '~(:definition/symbol definition)
                                                ~(:input options)
                                                ~(:output options)
                                                ~ensures)})
       ~(:definition/arguments definition)
       ~@(:definition/body definition))))


(defmacro defeffect
  "Define one external capability function.

  (defeffect find-user
    \"Returns the user with `user-id`, or nil.\"
    {:input [:cat :any :int]
     :output [:maybe User]}
    [database user-id]
    (jdbc/execute-one! database [\"select * from users where id = ?\" user-id]))

  The result is an ordinary function. Generated checks never run its body: they
  replace it with a function that validates its arguments against `:input` and
  returns values generated from `:output`."
  [effect-name & body]
  (expand :effect (parse-definition "defeffect" effect-name body)))


(defmacro defcontract
  "Define a function with guarantees.

  (defcontract best-score
    \"Returns the user's highest score, or nil when they have none.\"
    {:input [:cat :any :int]
     :output [:maybe :int]
     :ensures [score-belongs-to-user?]}
    [database user-id]
    (some->> (find-scores database user-id) seq (reduce max)))

  `:input` is a Malli `:cat` schema of the arguments and `:output` the schema of
  the return value. Each `:ensures` predicate is called as
  `(predicate argument-vector output)`. The result is an ordinary function;
  `compose.check/check` exercises it with generated arguments and generated
  effects."
  [contract-name & body]
  (expand :contract (parse-definition "defcontract" contract-name body)))


(defn effect?
  "True when `value` is a Var defined by `defeffect`."
  [value]
  (and (var? value) (= :effect (:compose/kind (meta value)))))


(defn contract?
  "True when `value` is a Var defined by `defcontract`."
  [value]
  (and (var? value) (= :contract (:compose/kind (meta value)))))


(defn input-schema
  "The compiled `:input` schema of an effect or contract Var."
  [definition-var]
  (first (malli/children (:malli/schema (meta definition-var)))))


(defn output-schema
  "The compiled `:output` schema of an effect or contract Var."
  [definition-var]
  (second (malli/children (:malli/schema (meta definition-var)))))


(defn ensures
  "The `:ensures` predicates of a contract Var, as Vars or functions."
  [contract-var]
  (:compose/ensures (meta contract-var)))
