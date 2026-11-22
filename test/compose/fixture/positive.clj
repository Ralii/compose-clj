(ns compose.fixture.positive
  "A contract whose input schema Malli cannot generate."
  (:require
    [compose.core :refer [defcontract]]))


(defcontract increment
  "Increments a positive number."
  {:input [:cat [:fn pos?]]
   :output :int}
  [number]
  (inc number))
