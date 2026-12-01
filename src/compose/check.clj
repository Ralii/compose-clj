(ns compose.check
  "Generated checks for contracts.

  A check calls a contract with arguments generated from its `:input` schema.
  Every loaded `defeffect` is replaced for the duration of the check: no effect
  body ever runs. An effect the contract calls validates its arguments against
  its `:input` schema and returns values generated from its `:output` schema.

  Effect return values are part of the generated case, so test.check shrinks
  them together with the arguments and a printed seed replays the same run.
  Contracts called by the checked contract run for real.

  Checks replace Var roots, so do not run checks in parallel."
  (:require
    [clojure.string :as str]
    [clojure.test.check :as test-check]
    [clojure.test.check.generators :as generators]
    [clojure.test.check.properties :as properties]
    [compose.core :as compose]
    [malli.core :as malli]
    [malli.error :as malli-error]
    [malli.generator :as malli-generator]))


(def default-options
  {:trials 100
   :max-effect-calls 1000})


(def ^:private max-outputs-per-effect 3)


(defn- loaded-effects
  []
  (into (sorted-map)
        (comp (mapcat (comp vals ns-interns))
              (filter compose/effect?)
              (map (juxt symbol identity)))
        (all-ns)))


(defn- outputs-generator
  [effects]
  (generators/fmap #(zipmap (keys effects) %)
                   (apply generators/tuple
                          (map #(generators/vector (malli-generator/generator (compose/output-schema %))
                                                   1
                                                   max-outputs-per-effect)
                               (vals effects)))))


(defn- case-generator
  [contract-var reached-effects]
  (generators/fmap (fn [[arguments effect-outputs]]
                     {:case/arguments (vec arguments)
                      :case/effect-outputs effect-outputs})
                   (generators/tuple (malli-generator/generator (compose/input-schema contract-var))
                                     (outputs-generator reached-effects))))


(defn- effect-mock
  [effect-symbol effect-var generated-case calls unreached options]
  (fn [& arguments]
    (let [arguments (vec arguments)
          outputs (get-in generated-case [:case/effect-outputs effect-symbol])
          call-index (count (filter #(= effect-symbol (:call/effect %)) @calls))
          call {:call/effect effect-symbol
                :call/arguments arguments}]
      (cond
        (nil? outputs)
        (do (swap! unreached conj effect-symbol)
            (throw (ex-info (str effect-symbol " was not reached before; the check restarts with it")
                            {:error/type :compose/unreached-effect
                             :call/effect effect-symbol})))

        (<= (:max-effect-calls options) call-index)
        (do (swap! calls conj (assoc call :call/rejected :call-limit))
            (throw (ex-info (str effect-symbol " was called more than " (:max-effect-calls options)
                                 " times in one case")
                            {:error/type :compose/effect-call-limit
                             :call/effect effect-symbol})))

        (not (malli/validate (compose/input-schema effect-var) arguments))
        (do (swap! calls conj (assoc call
                                     :call/rejected :invalid-arguments
                                     :call/explanation (malli/explain (compose/input-schema effect-var)
                                                                      arguments)))
            (throw (ex-info (str effect-symbol " was called with arguments outside its :input schema")
                            {:error/type :compose/invalid-effect-arguments
                             :call/effect effect-symbol
                             :call/arguments arguments})))

        :else
        (let [output (nth outputs (min call-index (dec (count outputs))))]
          (swap! calls conj (assoc call :call/output output))
          output)))))


(defn- ensure-result
  [index ensure arguments output]
  (let [result {:ensure/index index
                :ensure/name (when (var? ensure) (symbol ensure))}]
    (try
      (assoc result :ensure/passed? (boolean (ensure arguments output)))
      (catch Exception exception
        (assoc result
               :ensure/passed? false
               :ensure/error exception)))))


(defn- run-case
  [contract-var loaded generated-case options]
  (let [calls (atom [])
        unreached (atom #{})
        arguments (:case/arguments generated-case)
        outcome (try
                  {:case/output (with-redefs-fn
                                  (into {}
                                        (map (fn [[effect-symbol effect-var]]
                                               [effect-var (effect-mock effect-symbol effect-var generated-case
                                                                        calls unreached options)]))
                                        loaded)
                                  #(apply contract-var arguments))}
                  (catch Throwable throwable
                    {:case/error throwable}))
        output (:case/output outcome)
        output-explanation (when-not (contains? outcome :case/error)
                             (malli/explain (compose/output-schema contract-var) output))
        ensure-results (when-not (contains? outcome :case/error)
                         (into []
                               (map-indexed #(ensure-result %1 %2 arguments output))
                               (compose/ensures contract-var)))]
    (merge generated-case
           outcome
           {:case/output-explanation output-explanation
            :case/ensures ensure-results
            :case/calls @calls
            :case/unreached @unreached
            :case/passed? (and (not (contains? outcome :case/error))
                               (nil? output-explanation)
                               (every? :ensure/passed? ensure-results)
                               (not-any? :call/rejected @calls))})))


(defn- quick-check
  [contract-var loaded reached-effects seed options]
  (let [unreached (atom #{})
        property (properties/for-all*
                   [(case-generator contract-var (select-keys loaded reached-effects))]
                   (fn [generated-case]
                     (let [result (run-case contract-var loaded generated-case options)]
                       (swap! unreached into (:case/unreached result))
                       (or (boolean (seq (:case/unreached result)))
                           (:case/passed? result)))))]
    {:run/result (test-check/quick-check (:trials options) property :seed seed)
     :run/unreached @unreached}))


(defn- failure-report
  [contract-var loaded result options]
  (when-not (:pass? result)
    (run-case contract-var
              loaded
              (or (-> result :shrunk :smallest first)
                  (-> result :fail first))
              options)))


(defn check
  "Generatively check one contract Var and return a report.

  Options:
  - `:trials`, the number of generated cases (default 100);
  - `:seed`, the test.check seed; a report's `:check/seed` replays its run;
  - `:max-effect-calls`, how many times one case may call one effect before it
    fails (default 1000), so loops over effects cannot hang a check.

  A failing report's `:check/failure` is the smallest failing case: its
  arguments, every effect call with its arguments and generated return value,
  the output, and which schema or postcondition failed."
  ([contract-var]
   (check contract-var {}))
  ([contract-var options]
   (when-not (compose/contract? contract-var)
     (throw (ex-info (str contract-var " is not a Var defined by defcontract")
                     {:error/type :compose/not-a-contract
                      :compose/value contract-var})))
   (let [options (merge default-options options)
         seed (or (:seed options) (System/currentTimeMillis))
         loaded (loaded-effects)
         report {:check/contract (symbol contract-var)
                 :check/trials (:trials options)
                 :check/seed seed}]
     (try
       (loop [reached-effects (sorted-set)]
         (let [run (quick-check contract-var loaded reached-effects seed options)
               result (:run/result run)]
           (if (and (:pass? result) (seq (:run/unreached run)))
             (recur (into reached-effects (:run/unreached run)))
             (assoc report
                    :check/passed? (:pass? result)
                    :check/tests (:num-tests result)
                    :check/effects (vec (into reached-effects (:run/unreached run)))
                    :check/failure (failure-report contract-var loaded result options)))))
       (catch Exception exception
         (assoc report
                :check/passed? false
                :check/tests 0
                :check/error exception))))))


(defn contracts
  "Find contract Vars in `namespace-scope`.

  A root symbol matches that namespace and its loaded dot-separated descendants
  without loading anything. A collection of symbols names exact namespaces,
  requiring each namespace first."
  [namespace-scope]
  (let [namespaces (if (symbol? namespace-scope)
                     (let [prefix (str namespace-scope ".")]
                       (filter (fn [namespace]
                                 (let [namespace-name (ns-name namespace)]
                                   (or (= namespace-scope namespace-name)
                                       (str/starts-with? (str namespace-name) prefix))))
                               (all-ns)))
                     (do (run! require namespace-scope)
                         namespace-scope))]
    (->> namespaces
         (mapcat (comp vals ns-interns))
         (filter compose/contract?)
         (sort-by symbol)
         vec)))


(defn check-all
  "Check every contract in `namespace-scope`; see `contracts` for scope rules."
  ([namespace-scope]
   (check-all namespace-scope {}))
  ([namespace-scope options]
   (mapv #(check % options) (contracts namespace-scope))))


(defn- format-explanation
  [explanation]
  (pr-str (malli-error/humanize explanation)))


(defn- format-call
  [call]
  (str "    " (:call/effect call) " " (pr-str (:call/arguments call))
       (case (:call/rejected call)
         :invalid-arguments (str " REJECTED: arguments outside :input "
                                 (format-explanation (:call/explanation call)))
         :call-limit " REJECTED: call limit reached"
         (str " => " (pr-str (:call/output call))))))


(defn- format-ensure
  [ensure]
  (str "  ensures failed: " (or (:ensure/name ensure) (str "predicate at index " (:ensure/index ensure)))
       (when-let [error (:ensure/error ensure)]
         (str " (threw: " (ex-message error) ")"))))


(defn- format-failure
  [failure]
  (concat
    [(str "  arguments: " (pr-str (:case/arguments failure)))]
    (if (seq (:case/calls failure))
      (cons "  effect calls:" (map format-call (:case/calls failure)))
      ["  effect calls: none"])
    (if-let [error (:case/error failure)]
      [(str "  threw: " (.getName (class error)) ": " (ex-message error))]
      (concat
        [(str "  output: " (pr-str (:case/output failure)))]
        (when-let [explanation (:case/output-explanation failure)]
          [(str "  output outside :output " (format-explanation explanation))])
        (map format-ensure (remove :ensure/passed? (:case/ensures failure)))))))


(defn format-report
  "A human-readable description of a `check` report."
  [report]
  (str/join
    "\n"
    (concat
      [(str (if (:check/passed? report) "PASS " "FAIL ")
            (:check/contract report)
            " (" (:check/tests report) " of " (:check/trials report) " cases, seed " (:check/seed report) ")")]
      (when-let [error (:check/error report)]
        [(str "  error: " (ex-message error)
              (when-let [schema (get-in (ex-data error) [:data :schema])]
                (str " for schema " (pr-str schema))))])
      (some-> (:check/failure report) format-failure)
      (when-not (:check/passed? report)
        [(str "  replay: (compose.check/check #'" (:check/contract report)
              " {:seed " (:check/seed report) "})")]))))
