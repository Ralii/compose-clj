# compose-clj

**Make your Clojure application check its own contracts.**

Use `defeffect` for impure operations like database queries, HTTP requests,
and clock reads. Use `defcontract` for the promises one module makes to
another: what it accepts, what it returns, and what must be true of the result.
Then run `check-all` to test those promises across your application.

Compose uses your Malli schemas to generate both the inputs to your contracts
and the values their effects return. Your application logic runs as written,
but calls through effect Vars get generated values instead of making real
requests. You can test how modules work together without writing a mock for
each test or starting a database.

When a check fails, Compose shrinks the inputs and effect results together and
shows you the counterexample, the effect calls, and a seed to replay it.

## See it in action

A scores module needs to promise callers that scores arrive in ascending order.
The database module only promises to return a vector of integers. Compose lets
you check that the scores module keeps its promise even when the database
returns scores out of order.

### 1. Mark the database query as an effect

This example uses `next.jdbc` and a JDBC driver in the application, with a
`scores` table containing integer `user_id` and `score` columns. The generated
checks below don't need that table or a running database.

```clojure
(ns app.scores.db
  (:require [compose.core :refer [defeffect]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as result-set]))

(defeffect find-scores
  "Returns every score of the user."
  {:input [:cat :any :int]
   :output [:vector :int]}
  [database user-id]
  (mapv :score (jdbc/execute! database
                              ["select score from scores where user_id = ?" user-id]
                              {:builder-fn result-set/as-unqualified-lower-maps})))
```

### 2. State the promise at the module boundary

The output schema says `ranked-scores` returns integers in a vector. The
postcondition adds the guarantee callers actually need: they're sorted.

```clojure
(ns app.scores.core
  (:require [compose.core :refer [defcontract]]
            [app.scores.db :as scores-db]))

(defn ascending?
  [_arguments output]
  (= output (sort output)))

(defcontract ranked-scores
  "Returns the user's scores in ascending order."
  {:input [:cat :any :int]
   :output [:vector :int]
   :ensures [ascending?]}
  [database user-id]
  (vec (sort (scores-db/find-scores database user-id))))
```

### 3. Check one contract

```clojure
(require '[app.scores.core :as scores]
         '[compose.check :as check])

(:check/passed? (check/check #'scores/ranked-scores))
;; => true
```

Try removing the sort so `ranked-scores` returns the effect's result directly.
The output still matches `[:vector :int]`, but the check finds a case that
breaks `ascending?`:

```clojure
(println (check/format-report (check/check #'scores/ranked-scores {:seed 42})))
```

```text
FAIL app.scores.core/ranked-scores (4 of 100 cases, seed 42)
  arguments: [nil 0]
  effect calls:
    app.scores.db/find-scores [nil 0] => [0 -1]
  output: [0 -1]
  ensures failed: app.scores.core/ascending?
  replay: (compose.check/check #'app.scores.core/ranked-scores {:seed 42})
```

A case also fails if the contract throws, returns a value outside its output
schema, or calls an effect with invalid arguments. For example, passing a
string user ID to `find-scores` fails the check even if the contract returns a
sorted vector.

## Check the whole application

Load your application, then pass its root namespace symbol to `check-all`.
`(check/check-all 'app)` checks contracts in `app` and its loaded subnamespaces,
like `app.scores.core`, but not `app-tools`. It doesn't scan the classpath or
load namespaces. In a larger application, require the entry points that bring
in your contract namespaces instead of listing each namespace by hand.

```clojure
(ns app.contracts-test
  (:require [app.scores.core]
            [clojure.test :refer [deftest is]]
            [compose.check :as check]))

(deftest application-contracts-test
  (let [reports (check/check-all 'app {:trials 200})]
    (is (seq reports) "No application contracts found")
    (doseq [report reports]
      (is (:check/passed? report) (check/format-report report)))))
```

To target exact namespaces instead, use a vector such as
`(check/check-all '[app.scores.core])`. That form requires the listed
namespaces before checking them. Both forms return one report per contract.
Run them serially: checks temporarily replace effect Vars.

## Install

Compose is not on Clojars yet. Run `bb install` from this checkout to install
it into your local Maven repository, then add it to your app's `deps.edn`:

```clojure
{:deps {io.github.ralii/compose-clj {:mvn/version "0.1.0"}}}
```

Requires Clojure 1.12 and Malli 0.20. See [clj-kondo](#clj-kondo) for editor and
lint support.

## Reference

### Definitions and Malli

`defeffect` and `defcontract` define ordinary functions. Both take one
argument vector and an attribute map with `:input` (a Malli `:cat` or `:catn`
schema) and `:output`. Other attributes become Var metadata. Contracts can
also declare `:ensures`: each predicate receives `(argument-vector output)`.
Named predicates are stored as Vars so redefinitions take effect; anonymous
functions work too.

Both macros expose a Malli function schema in `:malli/schema`, including a
guard for the contract's postconditions. Malli instrumentation can validate
ordinary calls. For generative checks, use Compose rather than
`malli.instrument/check`, which doesn't replace effects.

### Generated cases

Compose discovers which effects a contract reaches and restarts with the same
seed when it needs values for a newly reached effect. It generates one to three
return values per effect per case, uses them in order, and repeats the last
value on later calls. Called contracts run their real bodies, with the same
generated effects.

`check` and `check-all` accept these options:

| Option | Default | Purpose |
| --- | --- | --- |
| `:trials` | `100` | Number of generated cases per contract. |
| `:seed` | Chosen at runtime | Reproduce generated cases with the same settings. |
| `:max-effect-calls` | `1000` | Fail a case that calls the same effect too many times. |

### Limits

- **Only calls through effect Vars are replaced.** Unwrapped I/O, previously
  captured effect functions, and direct-linked calls still run for real.
  Don't run checks alongside other checks or code that uses the same effects.
- **Effects are restored when the contract returns.** Keep postconditions and
  schema predicates pure, and realize any lazy work that calls effects before
  returning.
- **Generated effects have no state.** A generated read doesn't see a previous
  write. Use integration tests for real database or service behavior.
- **Malli must be able to generate values.** Contract inputs and reached effect
  outputs need generators. Add `:gen/gen` where Malli can't infer one; otherwise
  the check reports a `:check/error`.

### clj-kondo

Compose exports lint configuration so clj-kondo treats both macros like `defn`.
Import it once per project:

```sh
clj-kondo --copy-configs --dependencies --lint "$(clojure -Spath)"
```

Or add it by hand:

```edn
{:lint-as {compose.core/defeffect clojure.core/defn
           compose.core/defcontract clojure.core/defn}}
```

## Development

```sh
bb test     # Kaocha
bb lint     # clj-kondo
bb run-dev  # local nREPL; the chosen port is printed and written to .nrepl-port
bb install  # install the JAR locally; restart consuming REPLs after reinstalling
cljstyle fix src test
```
