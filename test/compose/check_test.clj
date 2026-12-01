(ns compose.check-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [compose.check :as check]
    [compose.fixture.positive :as positive]
    [compose.fixture.scores :as scores]
    [compose.fixture.scores-db :as scores-db]))


(use-fixtures :each
  (fn [test-function]
    (reset! scores-db/real-calls 0)
    (test-function)
    (is (zero? @scores-db/real-calls) "a real effect body ran during a check")))


(def ^:private options
  {:trials 50})


(defn- failure
  [contract-var]
  (:check/failure (check/check contract-var options)))


(deftest passing-contract-test
  (let [report (check/check #'scores/best-score options)]
    (testing "a correct contract passes every generated case"
      (is (:check/passed? report))
      (is (= 50 (:check/tests report)))
      (is (nil? (:check/failure report))))
    (testing "the report names the effects the contract reached"
      (is (= ['compose.fixture.scores-db/find-scores] (:check/effects report))))))


(deftest ensures-pass-test
  (testing "named and anonymous postconditions that hold pass"
    (is (:check/passed? (check/check #'scores/ranked-scores options)))))


(deftest nested-contract-test
  (let [report (check/check #'scores/scoreboard options)]
    (testing "a contract called by the checked contract runs for real"
      (is (:check/passed? report)))
    (testing "effects reached through a nested contract are generated too"
      (is (= ['compose.fixture.scores-db/find-scores
              'compose.fixture.scores-db/now-millis]
             (:check/effects report))))))


(deftest effect-output-shrinking-test
  (let [case (failure #'scores/average-score)]
    (testing "the failure is the exception the contract threw"
      (is (instance? ArithmeticException (:case/error case))))
    (testing "the effect output that caused it shrinks to the smallest value"
      (is (= [[]] (mapv :call/output (:case/calls case)))))))


(deftest ensures-failure-test
  (let [case (failure #'scores/unsorted-scores)
        [call] (:case/calls case)]
    (testing "the failing postcondition is named"
      (is (= [{:ensure/index 0
               :ensure/name 'compose.fixture.scores/ascending?
               :ensure/passed? false}]
             (:case/ensures case))))
    (testing "the trace shows the generated effect output the contract returned"
      (is (= (:call/output call) (:case/output case)))
      (is (= 2 (count (:case/output case)))))))


(deftest invalid-effect-arguments-test
  (let [[call] (:case/calls (failure #'scores/scores-by-name))]
    (testing "an effect called outside its :input schema rejects the call"
      (is (= :invalid-arguments (:call/rejected call)))
      (is (string? (second (:call/arguments call))))
      (is (some? (:call/explanation call))))))


(deftest output-schema-test
  (let [case (failure #'scores/score-count)]
    (testing "an output outside the :output schema fails"
      (is (int? (:case/output case)))
      (is (some? (:case/output-explanation case))))))


(deftest effect-call-limit-test
  (let [case (:check/failure (check/check #'scores/page-total (assoc options :max-effect-calls 20)))]
    (testing "a loop over an effect fails instead of hanging"
      (is (= :call-limit (:call/rejected (peek (:case/calls case)))))
      (is (= 21 (count (:case/calls case)))))))


(deftest seed-replay-test
  (let [report (check/check #'scores/unsorted-scores options)
        replay (check/check #'scores/unsorted-scores (assoc options :seed (:check/seed report)))]
    (testing "a report's seed replays the same smallest failure"
      (is (= (:check/failure report) (:check/failure replay)))
      (is (= (:check/tests report) (:check/tests replay))))))


(deftest check-error-test
  (testing "only contracts can be checked"
    (is (= :compose/not-a-contract
           (try (check/check #'scores-db/find-scores)
                nil
                (catch Exception exception
                  (:error/type (ex-data exception)))))))
  (testing "a schema Malli cannot generate fails the report instead of throwing"
    (let [report (check/check #'positive/increment options)]
      (is (false? (:check/passed? report)))
      (is (some? (:check/error report))))))


(deftest check-all-test
  (let [reports (check/check-all ['compose.fixture.scores] options)]
    (testing "every contract in the namespace is checked in name order"
      (is (= '[compose.fixture.scores/average-score
               compose.fixture.scores/best-score
               compose.fixture.scores/page-total
               compose.fixture.scores/ranked-scores
               compose.fixture.scores/score-count
               compose.fixture.scores/scoreboard
               compose.fixture.scores/scores-by-name
               compose.fixture.scores/unsorted-scores]
             (mapv :check/contract reports))))
    (testing "correct contracts pass and broken ones fail"
      (is (= '#{compose.fixture.scores/best-score
                compose.fixture.scores/ranked-scores
                compose.fixture.scores/scoreboard}
             (set (map :check/contract (filter :check/passed? reports))))))))


(deftest check-all-root-namespace-test
  (let [namespace-symbols '[compose.check-test.app
                            compose.check-test.app.orders.internal
                            compose.check-test.app-tools]]
    (try
      (doseq [namespace-symbol namespace-symbols]
        (binding [*ns* (create-ns namespace-symbol)]
          (eval '(compose.core/defcontract ready {:input [:cat] :output :keyword} [] :ready))))
      (testing "a root matches itself and loaded descendants, not similarly named namespaces"
        (let [reports (check/check-all 'compose.check-test.app {:trials 2 :seed 42})]
          (is (= '[compose.check-test.app/ready
                   compose.check-test.app.orders.internal/ready]
                 (mapv :check/contract reports)))
          (is (every? :check/passed? reports))
          (is (= [2 2] (mapv :check/tests reports)))))
      (testing "the root is not required when it has not been loaded"
        (is (= [] (check/check-all 'compose.check-test.unloaded))))
      (finally
        (run! remove-ns namespace-symbols)))))


(deftest format-report-test
  (let [report (check/check #'scores/unsorted-scores options)
        text (check/format-report report)]
    (testing "a failing report shows the case, the trace, and how to replay it"
      (is (str/starts-with? text "FAIL compose.fixture.scores/unsorted-scores"))
      (is (str/includes? text "compose.fixture.scores-db/find-scores"))
      (is (str/includes? text "ensures failed: compose.fixture.scores/ascending?"))
      (is (str/includes? text (str "{:seed " (:check/seed report) "}")))))
  (testing "a passing report is one line"
    (is (re-matches #"PASS compose\.fixture\.scores/best-score \(50 of 50 cases, seed \d+\)"
                    (check/format-report (check/check #'scores/best-score options))))))
