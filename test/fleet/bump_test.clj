(ns fleet.bump-test
  "The bump sweep's pure parts: config, report classification and the Jolt
  pin decision. The report fixture is the antq fork's recording."
  (:require [clojure.test :refer [deftest is]]
            [fleet.bump :as bump]
            [fleet.refresh :as refresh]))

(def ^:private fx "test/fixtures/bump/")

(defn- report [] (refresh/read-json-file (str fx "report.json") false))
(defn- status [] (refresh/read-json-file (str fx "status.json") false))

(defn- names [entries] (mapv :name entries))

(deftest bump-config-test
  (let [cfg (bump/bump-config {:bump {:ebb {:reviewers ["burinc"]}
                                      :glitter {}
                                      :ensemble {:reviewers []}
                                      :ents {:reviewers [""]}}})]
    (is (= {:reviewers ["burinc"]} (get cfg "ebb")))
    (doseq [r ["glitter" "ensemble" "ents"]]
      (is (= {:error "no reviewers in fleet.json bump.<repo>"} (get cfg r)) r)))
  (is (= {} (bump/bump-config {})))
  (is (= {} (bump/bump-config {:bump nil}))))

(deftest select-repos-test
  (let [cfg {"ebb" {:reviewers ["a"]} "ensemble" {:reviewers ["a"]} "ents" {:reviewers ["a"]}}]
    (is (= ["ebb" "ensemble" "ents"] (bump/select-repos cfg nil)))
    (is (= ["ebb" "ensemble" "ents"] (bump/select-repos cfg "  ")))
    (is (= ["ensemble" "ebb"] (bump/select-repos cfg "ensemble, ebb")))
    (is (= ["ebb" "ensemble"] (bump/select-repos cfg "ebb ensemble, ebb")))
    (let [e (try (bump/select-repos cfg "ebb nope") (catch Exception e e))]
      (is (= "unknown repos in request: nope" (ex-message e)))
      (is (= {:unknown ["nope"]} (ex-data e))))))

(deftest classify-test
  (let [{:keys [bump held unresolved]} (bump/classify (report))]
    (is (= ["no-such/lib"] (names unresolved)))
    (is (= ["jolt-lang/jolt" "jolt-lang/jolt" "jolt-lang/nrepl"] (names bump)))
    (is (= ["actions/checkout" "net.b12n/phikun" "selmer/selmer"] (names held)))))

(deftest jolt-upgradable-test
  (is (true? (bump/jolt-upgradable? {:name "jolt-lang/jolt" :project "github-action"
                                     :extra {:type "jolt-env-pin"}})))
  (is (false? (bump/jolt-upgradable? {:name "jolt-lang/jolt" :project "github-action"
                                      :extra {:type "uses"}})))
  (is (false? (bump/jolt-upgradable? {:name "x/y" :project "github-action"
                                      :extra {:type "jolt-env-pin"}})))
  (is (true? (bump/jolt-upgradable? {:name "x/y" :project "clojure" :type "git-tag-and-sha"})))
  (is (false? (bump/jolt-upgradable? {:name "x/y" :project "clojure" :type "git-sha"}))))

(deftest jolt-target-test
  (let [e (fn [v] {:name "jolt-lang/jolt" :project "github-action"
                   :extra {:type "jolt-env-pin"} :latest-version v})]
    (is (= "0.8.32" (bump/jolt-target {:bump [(e "v0.8.9") (e "v0.8.32")]})))
    (is (= "1.0" (bump/jolt-target {:bump [(e "v1.0") (e "v0.9.9")]})))
    (is (= "1.0" (bump/jolt-target {:bump [(e "v0.9.9") (e "v1.0")]})))
    (is (nil? (bump/jolt-target {:bump []})))
    (is (nil? (bump/jolt-target {:bump [{:name "jolt-lang/nrepl" :latest-version "v0.4.6"}]}))))
  (is (= "0.8.32" (bump/jolt-target (bump/classify (report))))))

(deftest pin-decision-test
  (let [s (status)]
    (is (= {:bump? true :reason nil} (bump/pin-decision s "ebb" "0.8.32")))
    (is (= {:bump? false :reason "canary at jolt 0.8.33: no result yet"}
           (bump/pin-decision s "ebb" "0.8.33")))
    (is (= {:bump? false :reason "canary at jolt 0.8.32: fail"}
           (bump/pin-decision s "glitter" "0.8.32")))
    (is (= {:bump? false :reason "not in the canary fleet, so the Jolt pin stays"}
           (bump/pin-decision s "raygui-jlt" "0.8.32")))
    (is (= {:bump? false :reason nil} (bump/pin-decision s "ebb" nil)))))
