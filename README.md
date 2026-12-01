# compose-clj

Generative checks for Clojure functions with side effects, built on Malli.

Two definitions:

- **`defeffect`** defines one external capability: a database query, a clock
  read, an HTTP request.
- **`defcontract`** defines a function with guarantees: Malli input and output
  schemas plus postconditions.

`compose.check/check` calls a contract with generated arguments. While the
contract runs, the checker replaces loaded effect Vars with stand-ins that
validate their arguments against `:input` and return values generated from
`:output`.

What this adds to Malli:

- **Calls through effect Vars use generated results.** A contract can call a
  database effect through its Var without touching the database.
  `malli.instrument/check` does not replace effects.
- **Effect return values are part of the generated case.** They shrink together
  with the arguments, and the printed seed replays the same failure. A Malli
  function generator draws fresh random output on every call, outside
  test.check's control.
- **Failures show every effect call:** its arguments and what it returned.

## Install

```clojure
{:deps {io.github.ralii/compose-clj {:mvn/version "0.1.0"}}}
```

Requires Clojure 1.12 and Malli 0.20. The library is not on Clojars yet; build
and install it into your local Maven repository from this checkout with
`bb install`. Then set up clj-kondo once, as described under
[clj-kondo](#clj-kondo).

## Effects

This example uses `com.github.seancorfield/next.jdbc` and a JDBC driver in the
application. It expects a `scores` table with integer `user_id` and `score`
columns.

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

The result is an ordinary `defn`. The option map is the `defn` attribute map:
`:input` (a Malli `:cat` schema of the arguments) and `:output` are required, and
any other keys become Var metadata as usual.

## Contracts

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

Contracts call effects and other contracts directly. Each `:ensures` predicate is
called as `(predicate argument-vector output)`. Symbols become Vars, so
redefining a predicate takes effect immediately; anonymous functions work too.

Both macros store a Malli function schema in `:malli/schema`, with the
`:ensures` predicates as the schema's guard. Malli instrumentation therefore
works unchanged:

```clojure
(malli.instrument/collect! {:ns ['app.scores.core]})
(malli.instrument/instrument!)   ; now checks input, output, and :ensures on every call
```

Don't use `malli.instrument/check` on effects: it calls them for real.

## Checking

```clojure
(require '[compose.check :as check])

(check/check #'app.scores.core/ranked-scores)
;; => #:check{:contract app.scores.core/ranked-scores, :passed? true, :tests 100,
;;            :trials 100, :seed 1795343882187,
;;            :effects [app.scores.db/find-scores], :failure nil}

(println (check/format-report (check/check #'app.scores.core/unsorted-scores)))
```

```text
FAIL app.scores.core/unsorted-scores (6 of 100 cases, seed 1795343882339)
  arguments: [nil 0]
  effect calls:
    app.scores.db/find-scores [nil 0] => [0 -1]
  output: [0 -1]
  ensures failed: app.scores.core/ascending?
  replay: (compose.check/check #'app.scores.core/unsorted-scores {:seed 1795343882339})
```

A case fails when the contract throws, returns a value outside `:output`, breaks
an `:ensures` predicate, or calls an effect with arguments outside that effect's
`:input`. That last one catches mistakes like passing a string id where the
effect takes an integer.

In a test:

```clojure
(deftest ranked-scores-test
  (let [report (check/check #'app.scores.core/ranked-scores)]
    (is (:check/passed? report) (check/format-report report))))
```

Options: `:trials` (default 100), `:seed`, and `:max-effect-calls` (default
1000). The last one is how many times one case may call one effect; it stops a
loop over an effect, such as paging until an empty page, from hanging the check.

### Check the whole application

Load your application, then pass its root namespace symbol to `check-all`.
`(check/check-all 'app)` checks contracts in `app` and loaded namespaces such as
`app.scores.core`, but not `app-tools`. It does not scan the classpath or load
namespaces. If a separate entry point loads more contracts, require it too.

In your test suite, require the application entry point (`app.main` in this
example) and assert that every report passes:

```clojure
(ns app.contracts-test
  (:require [app.main]
            [clojure.test :refer [deftest is]]
            [compose.check :as check]))

(deftest application-contracts-test
  (let [reports (check/check-all 'app {:trials 200})]
    (is (seq reports) "No application contracts found")
    (doseq [report reports]
      (is (:check/passed? report) (check/format-report report)))))
```

To target exact namespaces instead, pass a vector, e.g.
`(check/check-all '[app.scores.core app.users.core])`. This form requires the
listed namespaces first. Run either form serially: checks temporarily replace
effect Vars.

### How effects are generated

- Every loaded `defeffect` Var is replaced while the checker invokes the
  contract, not only the ones the contract is expected to call. Nothing has to
  declare which effects a contract uses.
- The check discovers which effects the contract reaches. If a contract calls an
  effect that has no generated values yet, the check starts again with that
  effect included and the same seed. The report lists the reached effects in
  `:check/effects`.
- Each effect gets one to three generated return values per case. Its nth call
  returns the nth value and later calls repeat the last one. Shrinking moves
  toward a single value.
- Contracts called by the checked contract run for real, with the same
  generated effects.

## Limits

- **Generated effects don't keep state.** `find-scores` doesn't return what
  `save-score!` just stored, and generated values can be impossible in
  practice, such as duplicate primary keys. Contracts that depend on a
  sequence of effect calls need ordinary integration tests.
- **Checks replace Var roots.** Call effects through their Vars; a function
  captured before the check or called with direct linking bypasses the
  replacement. Don't run checks in parallel with each other or with code that
  uses the same effects.
- **Effect replacements end when the contract returns.** The checker restores
  the real effects before validating the result and calling `:ensures`. Keep
  postconditions and schema predicates pure, and realize any lazy work that
  calls effects before returning.
- **One arity per definition.** Multi-arity definitions are rejected.
- **The input schema must be generatable.** A check whose schema Malli can't
  generate, such as `[:fn pos?]`, fails with `:check/error`. Add `:gen/gen` or
  use a generatable schema.

## clj-kondo

Both macros have the shape of `defn` with an attribute map, so clj-kondo lints
them as `defn`: unresolved symbols in schemas and `:ensures`, arity mismatches
at call sites, and go-to-definition all work. The library exports the
configuration; import it once per project:

```bash
clj-kondo --copy-configs --dependencies --lint "$(clojure -Spath)"
```

or add it by hand:

```edn
{:lint-as {compose.core/defeffect clojure.core/defn
           compose.core/defcontract clojure.core/defn}}
```

## Development

```bash
bb test     # Kaocha
bb lint     # clj-kondo
bb run-dev  # local nREPL; the chosen port is printed and written to .nrepl-port
bb install  # build the jar and install it into ~/.m2; restart consuming REPLs after reinstalling
cljstyle fix src test
```
