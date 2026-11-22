(ns compose.core-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [compose.core :as compose :refer [defcontract defeffect]]
    [malli.core :as malli]
    [malli.instrument :as malli-instrument]))


(defn- error-type
  [throwable]
  (some #(:error/type (ex-data %))
        (take-while some? (iterate ex-cause throwable))))


(defn- expansion-error-type
  [form]
  (try
    (macroexpand form)
    (catch Exception exception
      (error-type exception))))


(defn- positive-output?
  [_arguments output]
  (pos? output))


(defeffect read-number
  "Returns the number it is given."
  {:input [:cat :int]
   :output :int
   :added "0.1.0"}
  [number]
  number)


(defcontract absolute
  "Returns the absolute value of a non-zero number."
  {:input [:cat :int]
   :output :int
   :ensures [positive-output?]}
  [number]
  (abs number))


(defcontract broken-absolute
  "Broken: returns its argument unchanged."
  {:input [:cat :int]
   :output :int
   :ensures [positive-output?]}
  [number]
  number)


(deftest effect-definition-test
  (testing "an effect is an ordinary function"
    (is (= 3 (read-number 3))))
  (testing "the Var carries a Malli function schema and its kind"
    (is (compose/effect? #'read-number))
    (is (not (compose/contract? #'read-number)))
    (is (= :=> (malli/type (:malli/schema (meta #'read-number)))))
    (is (= [:cat :int] (malli/form (compose/input-schema #'read-number))))
    (is (= :int (malli/form (compose/output-schema #'read-number)))))
  (testing "docstring, arglists, and other attribute-map keys behave as in defn"
    (is (= "Returns the number it is given." (:doc (meta #'read-number))))
    (is (= '([number]) (:arglists (meta #'read-number))))
    (is (= "0.1.0" (:added (meta #'read-number))))
    (is (not (contains? (meta #'read-number) :input)))))


(deftest contract-definition-test
  (testing "a contract is an ordinary function"
    (is (= 4 (absolute -4))))
  (testing "the Var carries its kind and its :ensures as Vars"
    (is (compose/contract? #'absolute))
    (is (not (compose/effect? #'absolute)))
    (is (= [#'positive-output?] (compose/ensures #'absolute))))
  (testing ":ensures become the guard of the Malli function schema"
    (is (= 3 (count (malli/children (:malli/schema (meta #'absolute)))))))
  (testing "Malli instrumentation enforces :ensures through the guard"
    (malli-instrument/collect! {:ns ['compose.core-test]})
    (malli-instrument/instrument! {:filters [(malli-instrument/-filter-var #{#'broken-absolute})]})
    (try
      (is (= ::malli/invalid-guard
             (try (broken-absolute -2)
                  nil
                  (catch Exception exception
                    (:type (ex-data exception))))))
      (finally
        (malli-instrument/unstrument! {:filters [(malli-instrument/-filter-var #{#'broken-absolute})]})))))


(deftest invalid-definition-test
  (testing "schemas are required"
    (is (= :compose/invalid-definition
           (expansion-error-type '(compose.core/defcontract missing-output {:input [:cat]} [] 1)))))
  (testing "an option map is required"
    (is (= :compose/invalid-definition
           (expansion-error-type '(compose.core/defeffect no-options [] 1)))))
  (testing "effects cannot declare postconditions"
    (is (= :compose/invalid-definition
           (expansion-error-type '(compose.core/defeffect with-ensures
                                                          {:input [:cat] :output :int :ensures [pos?]}
                                                          []
                                                          1)))))
  (testing "multi-arity definitions are rejected"
    (is (= :compose/invalid-definition
           (expansion-error-type '(compose.core/defcontract two-arities
                                                            {:input [:cat] :output :int}
                                                            ([] 1)
                                                            ([x] x)))))))


(deftest function-schema-test
  (testing "the input schema must describe the argument vector"
    (is (= :compose/invalid-schema
           (try (compose/function-schema 'app/number :int :int [])
                nil
                (catch Exception exception
                  (error-type exception))))))
  (testing "an unknown schema fails with the definition's name"
    (is (re-find #"app/number"
                 (try (compose/function-schema 'app/number [:cat :no-such-schema] :int [])
                      nil
                      (catch Exception exception
                        (ex-message exception)))))))
