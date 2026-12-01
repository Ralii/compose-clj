# compose-clj

**Let your Clojure app test what its modules promise each other.**

- Use `defeffect` for impure actions: read a file, query a database, call an API.
- Use `defcontract` for what a module accepts, returns, and promises to callers.
- Run `check-all` to test those promises across your app. Compose generates
  inputs and effect results from Malli schemas, so you don't write mocks or
  run the real effects during the contract call.

## Example

One module reads scores from a file. Another promises to return them sorted.

```clojure
;; src/app/store.clj
(ns app.store
  (:require [clojure.edn :as edn]
            [compose.core :refer [defeffect]]))

(defeffect read-scores
  {:input [:cat :string]
   :output [:vector :int]}
  [path]
  (edn/read-string (slurp path)))
```

```clojure
;; src/app/scores.clj
(ns app.scores
  (:require [app.store :as store]
            [compose.core :refer [defcontract]]))

(defcontract ranked-scores
  {:input [:cat :string]
   :output [:vector :int]
   :ensures [(fn [_ scores] (= scores (sort scores)))]}
  [path]
  (vec (sort (store/read-scores path))))
```

## Checking

Check one contract at the REPL. Compose makes up scores instead of reading a
file. If you remove the sort, the report shows a small failing example and a
seed to replay it.

```clojure
(require '[app.scores :as scores] '[compose.check :as check])

(println (check/format-report (check/check #'scores/ranked-scores)))
```

### Check the whole application

Load your app, then pass its root namespace. This checks every loaded contract
in `app` and its subnamespaces, one at a time.

```clojure
(doseq [report (check/check-all 'app)]
  (println (check/format-report report)))
```

To check only named namespaces, pass a vector: `(check/check-all '[app.scores])`.

Run checks serially. Call effects by name inside the contract; code that does
I/O directly or after the contract returns isn't replaced. Use integration
checks for the real effects and for reads that depend on earlier writes.

## Install

Not on Clojars yet. Run `bb install` from this checkout, then add to `deps.edn`:

```clojure
{:deps {io.github.ralii/compose-clj {:mvn/version "0.1.0"}}}
```

Requires Clojure 1.12 and Malli 0.20. To import the clj-kondo config:

```sh
clj-kondo --copy-configs --dependencies --lint "$(clojure -Spath)"
```
