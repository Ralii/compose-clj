(ns compose.fixture.scores-db
  "Effects whose real bodies must never run during a check."
  (:require
    [compose.core :refer [defeffect]]))


(def real-calls
  (atom 0))


(defeffect find-scores
  "Returns every score of the user."
  {:input [:cat :any :int]
   :output [:vector :int]}
  [_database _user-id]
  (swap! real-calls inc)
  (throw (ex-info "the real find-scores body ran" {:error/type :fixture/real-effect})))


(defeffect find-page
  "Returns one page of scores; an empty page ends the listing."
  {:input [:cat :any :int]
   :output [:vector :int]}
  [_database _page]
  (swap! real-calls inc)
  (throw (ex-info "the real find-page body ran" {:error/type :fixture/real-effect})))


(defeffect now-millis
  "Returns the current time in milliseconds."
  {:input [:cat]
   :output :int}
  []
  (swap! real-calls inc)
  (throw (ex-info "the real now-millis body ran" {:error/type :fixture/real-effect})))
