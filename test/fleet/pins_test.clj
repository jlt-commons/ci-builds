(ns fleet.pins-test
  "fleet.pins over an inline graph, and the pins-main argument handling."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleet.cli :as cli]
            [fleet.pins :as pins])
  (:import (java.io StringWriter)))

(defn- pin [& {:as over}]
  (merge {:dep "io.github.example/lib-a" :path ["deps"] :file "deps.edn" :tag nil :sha "1111111"
          :ref nil :resolved nil :state "behind"}
         over))

(defn- graph [& edges]
  {:libraries [{:id "example/lib-a" :latest {:tag "v1.0.0" :sha "aaa"}}
               {:id "example/lib-c" :latest {:tag nil :sha "ccc"}}
               {:id "other/thing" :latest {:tag "v2.0.0" :sha "ddd"}}]
   :edges (vec edges)})

(defn- edge [from to & pins] {:from from :to to :pins (vec pins)})

(deftest classify-a
  (let [rows (pins/classify (graph (edge "example/lib-a" "example/app" (pin :resolved "v0.9.0")))
                            {:org "example"})]
    (is (= 1 (count rows)))
    (is (= {:class "a" :tag "v0.9.0" :dependent "example/app" :library "example/lib-a"
            :dep "io.github.example/lib-a" :path ["deps"] :file "deps.edn" :sha "1111111"}
           (first rows)))))

(deftest classify-b
  (let [rows (pins/classify (graph (edge "example/lib-a" "example/app" (pin))) {:org "example"})]
    (is (= ["b"] (map :class rows)))
    (is (nil? (:tag (first rows))))))

(deftest classify-c
  (let [g (graph (edge "example/lib-c" "example/app" (pin :dep "io.github.example/lib-c")))]
    (is (= ["c"] (map :class (pins/classify g {:org "example"}))))
    (is (= ["c-accepted"]
           (map :class (pins/classify g {:org "example" :untagged #{"example/lib-c"}}))))
    (testing "the untagged id matches whatever the case"
      (is (= ["c-accepted"]
             (map :class (pins/classify g {:org "example" :untagged #{"Example/LIB-C"}})))))
    (testing "a tagged library listed as untagged is still b"
      (is (= ["b"] (map :class (pins/classify (graph (edge "example/lib-a" "example/app" (pin)))
                                              {:org "example" :untagged #{"example/lib-a"}})))))))

(deftest skips-tagged-and-ref
  (is (= [] (pins/classify
             (graph (edge "example/lib-a" "example/app"
                          (pin :tag "v0.9.0" :resolved "v0.9.0")
                          (pin :ref "main" :sha nil)
                          (pin :tag "v0.9.0" :ref "x")))
             {:org nil}))))

(deftest org-filter
  (let [g (graph (edge "example/lib-a" "example/app" (pin))
                 (edge "other/thing" "other/elsewhere" (pin :dep "io.github.other/thing")))]
    (is (= ["example/app"] (map :dependent (pins/classify g {:org "example"}))))
    (is (= ["example/app" "other/elsewhere"] (map :dependent (pins/classify g {:org nil}))))
    (testing "an org that is a prefix of another does not match it"
      (is (= [] (pins/classify g {:org "exam"}))))))

(deftest rows-are-sorted
  (let [g (graph (edge "example/lib-a" "example/zed" (pin :path ["deps"]))
                 (edge "example/lib-a" "example/app" (pin :path ["aliases" "test" "extra-deps"])
                       (pin :path ["aliases" "dev" "extra-deps"])))]
    (is (= [["example/app" ["aliases" "dev" "extra-deps"]]
            ["example/app" ["aliases" "test" "extra-deps"]]
            ["example/zed" ["deps"]]]
           (map (juxt :dependent :path) (pins/classify g {:org nil}))))))

(deftest untagged-ids-shapes
  (is (= #{} (pins/untagged-ids {})))
  (is (= #{"x/y"} (pins/untagged-ids {:untagged {"x/y" "why"}})))
  (is (= #{"x/y"} (pins/untagged-ids {:untagged {:x/y "why"}})))
  (is (thrown-with-msg? Exception #"fleet.json untagged must be an object"
                        (pins/untagged-ids {:untagged ["x/y"]}))))

;;; ------------------------------------------------------------- pins-main

(defn- run [f]
  (let [o (StringWriter.) e (StringWriter.)
        rc (binding [*out* o *err* e] (f))]
    {:rc rc :out (str o) :err (str e)}))

(defn- write-tmp [name text]
  (let [f (str (fs/create-temp-dir) "/" name)]
    (spit f text)
    f))

(def ^:private fixture-graph
  (graph (edge "example/lib-a" "jlt-commons/app" (pin :resolved "v0.9.0"))
         (edge "example/lib-a" "example/app" (pin) (pin :tag "v0.9.0"))
         (edge "example/lib-c" "example/app2" (pin :dep "io.github.example/lib-c"))))

(defn- graph-file [] (write-tmp "deps.json" (json/generate-string fixture-graph)))

(defn- fleet-env
  ([] (fleet-env "{\"projects\":[]}"))
  ([text] {"FLEET_JSON" (write-tmp "fleet.json" text)}))

(defn- pins-run [args & [env]]
  (run #(cli/pins-main args (or env (fleet-env)) {})))

(deftest pins-main-args
  (testing "usage errors exit 2"
    (let [f (graph-file)]
      (doseq [args [[] ["--in"] ["--in" f "--in" f] ["--in" f "--org"] ["--in" f "--org" " "]
                    ["--in" f "--org" "x" "--all"] ["--in" f "--all" "--org" "x"]
                    ["--in" f "--bogus"] ["--org" "x"] [f]]]
        (is (= 2 (:rc (pins-run args))) (pr-str args)))))
  (testing "an unreadable file exits 1 and names it"
    (let [r (pins-run ["--in" "/nonexistent/deps.json" "--all"])]
      (is (= 1 (:rc r)))
      (is (str/includes? (:err r) "pins: cannot read /nonexistent/deps.json: "))))
  (testing "JSON that is not a deps.json exits 1"
    (let [f (write-tmp "x.json" "{\"edges\": 3}")
          r (pins-run ["--in" f "--all"])]
      (is (= 1 (:rc r)))
      (is (str/includes? (:err r) (str "pins: " f " is not a deps.json")))
      (is (= 1 (:rc (pins-run ["--in" (write-tmp "y.json" "[1]") "--all"])))))))

(deftest pins-main-output
  (let [f (graph-file)
        parse #(json/parse-string (:out %) true)]
    (testing "--all keeps every bare pin"
      (let [r (pins-run ["--in" f "--all"])]
        (is (= 0 (:rc r)))
        (is (= [["example/app" "b"] ["example/app2" "c"] ["jlt-commons/app" "a"]]
               (map (juxt :dependent :class) (parse r))))))
    (testing "the default org is jlt-commons"
      (let [r (pins-run ["--in" f])]
        (is (= 0 (:rc r)))
        (is (= ["jlt-commons/app"] (map :dependent (parse r))))))
    (testing "--org picks another"
      (is (= ["example/app" "example/app2"]
             (map :dependent (parse (pins-run ["--in" f "--org" "example"]))))))
    (testing "fleet.json :untagged turns c into c-accepted"
      (let [env (fleet-env "{\"untagged\":{\"example/lib-c\":\"no releases yet\"}}")]
        (is (= ["b" "c-accepted" "a"]
               (map :class (parse (pins-run ["--in" f "--all"] env)))))))
    (testing "a bad untagged shape exits 1"
      (let [r (pins-run ["--in" f "--all"] (fleet-env "{\"untagged\":[\"x/y\"]}"))]
        (is (= 1 (:rc r)))
        (is (str/includes? (:err r) "pins: fleet.json untagged must be an object"))))))
