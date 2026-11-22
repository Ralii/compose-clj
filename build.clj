(ns build
  (:require
    [clojure.tools.build.api :as build-api]))


(def lib 'io.github.ralii/compose-clj)

(def version "0.1.0")

(def class-dir "target/classes")

(def jar-file (str "target/" (name lib) "-" version ".jar"))

(def basis (delay (build-api/create-basis {:project "deps.edn"})))


(defn clean
  [_options]
  (build-api/delete {:path "target"}))


(defn jar
  [options]
  (clean options)
  (build-api/write-pom {:class-dir class-dir
                        :lib lib
                        :version version
                        :basis @basis
                        :src-dirs ["src"]
                        :pom-data [[:description "Generative checks for Clojure functions with side effects, built on Malli"]]})
  (build-api/copy-dir {:src-dirs ["src" "resources"]
                       :target-dir class-dir})
  (build-api/jar {:class-dir class-dir
                  :jar-file jar-file})
  (println "Built" jar-file))


(defn install
  [options]
  (jar options)
  (build-api/install {:basis @basis
                      :lib lib
                      :version version
                      :jar-file jar-file
                      :class-dir class-dir})
  (println "Installed" lib version))
