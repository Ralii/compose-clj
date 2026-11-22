(ns compose.fixture.scores
  "Contracts over the scores effects, some correct and some deliberately broken."
  (:require
    [compose.core :refer [defcontract]]
    [compose.fixture.scores-db :as scores-db]))


(defn ascending?
  [_arguments output]
  (= output (sort output)))


(defcontract best-score
  "Returns the user's highest score, or nil when they have none."
  {:input [:cat :any :int]
   :output [:maybe :int]}
  [database user-id]
  (some->> (scores-db/find-scores database user-id) seq (reduce max)))


(defcontract ranked-scores
  "Returns the user's scores in ascending order."
  {:input [:cat :any :int]
   :output [:vector :int]
   :ensures [ascending? (fn [_arguments output] (vector? output))]}
  [database user-id]
  (vec (sort (scores-db/find-scores database user-id))))


(defcontract scoreboard
  "Returns the best score of every user and when the board was generated."
  {:input [:cat :any [:vector :int]]
   :output [:map
            [:scoreboard/scores [:vector [:maybe :int]]]
            [:scoreboard/generated-at :int]]}
  [database user-ids]
  {:scoreboard/scores (mapv #(best-score database %) user-ids)
   :scoreboard/generated-at (scores-db/now-millis)})


(defcontract average-score
  "Broken: divides by zero when the user has no scores."
  {:input [:cat :any :int]
   :output :double}
  [database user-id]
  (let [scores (scores-db/find-scores database user-id)]
    (double (/ (reduce + scores) (count scores)))))


(defcontract unsorted-scores
  "Broken: promises ascending order but returns scores as stored."
  {:input [:cat :any :int]
   :output [:vector :int]
   :ensures [ascending?]}
  [database user-id]
  (scores-db/find-scores database user-id))


(defcontract scores-by-name
  "Broken: passes a string where find-scores takes an integer id."
  {:input [:cat :any :int]
   :output [:vector :int]}
  [database user-id]
  (scores-db/find-scores database (str user-id)))


(defcontract score-count
  "Broken: promises a string but returns an integer."
  {:input [:cat :any :int]
   :output :string}
  [database user-id]
  (count (scores-db/find-scores database user-id)))


(defcontract page-total
  "Broken: pages until it sees an empty page, so a store that never returns one loops forever."
  {:input [:cat :any]
   :output :int}
  [database]
  (loop [page 0
         total 0]
    (let [scores (scores-db/find-page database page)]
      (if (empty? scores)
        total
        (recur (inc page) (+ total (count scores)))))))
