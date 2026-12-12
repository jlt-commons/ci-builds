(ns fleet.ripple-test
  (:require [clojure.test :refer [deftest is are testing]]
            [fleet.ripple :as ripple]))

(def ^:private cfg {"docs-engine" {:reviewers ["x"] :automerge false}
                    "a"           {:reviewers ["x"] :automerge false}
                    "writ"        {:reviewers ["x"] :automerge false}})

(defn- pin [& {:as m}]
  (merge {:dep "io.github.jolt-lang/time" :path ["deps"] :tag "v0.0.20"
          :sha "e8" :ref nil :resolved "v0.0.20" :state "behind" :file "deps.edn"}
         m))

(defn- edge [from to pins & [tag]]
  {:from from :to to :latest {:tag (or tag "v0.0.21") :sha "ff"} :pins pins})

(defn- graph [edges & [libs]]
  {:libraries (or libs []) :edges edges :ready edges})

(def ^:private time-lib
  {:id "jolt-lang/time" :waves [["jlt-commons/docs-engine"] ["x/y"]]})

(defn- opts [& {:as m}]
  (merge {:config cfg :bump-repos #{} :hold #{}} m))

(deftest ripple-config-test
  (is (= {"a" {:reviewers ["x"] :automerge false}}
         (ripple/ripple-config {:ripple {"a" {:reviewers ["x"]}}})))
  (is (= "no reviewers in fleet.json ripple.<repo>"
         (:error (get (ripple/ripple-config {:ripple {"a" {}}}) "a"))))
  (is (= {} (ripple/ripple-config {})))
  (is (thrown? Exception (ripple/ripple-config {:ripple []}))))

(deftest hold-ids-test
  (is (= #{"jlt-commons/writ"} (ripple/hold-ids {:hold ["Jlt-Commons/Writ"]})))
  (is (= #{} (ripple/hold-ids {})))
  (is (thrown? Exception (ripple/hold-ids {:hold "writ"})))
  (is (thrown? Exception (ripple/hold-ids {:hold [1]}))))

(deftest plan-deps-run-test
  (is (= {:runs [{:repo "docs-engine" :lane :deps
                  :focus ["io.github.jolt-lang/time"]
                  :notes [{:from "jolt-lang/time" :tag "v0.0.21" :wave 1 :waves 2}]}]
          :skipped []}
         (ripple/plan (graph [(edge "jolt-lang/time" "jlt-commons/docs-engine" [(pin)])]
                             [time-lib])
                      (opts)))))

(deftest plan-bump-repo-gets-no-focus-test
  (is (= [] (-> (ripple/plan (graph [(edge "jolt-lang/time" "jlt-commons/docs-engine" [(pin)])]
                                    [time-lib])
                             (opts :bump-repos #{"docs-engine"}))
                :runs first :focus))))

(deftest plan-pins-run-test
  (let [run (-> (ripple/plan (graph [(edge "jolt-lang/time" "jlt-commons/docs-engine"
                                           [(pin :tag nil :resolved "v0.1.0")])]
                                    [time-lib])
                             (opts))
                :runs first)]
    (is (= :pins (:lane run)))
    (is (= [] (:focus run)))))

(deftest plan-mixed-edge-takes-pins-lane-first-test
  (let [p (ripple/plan (graph [(edge "jolt-lang/time" "jlt-commons/docs-engine" [(pin)])
                               (edge "jlt-commons/lib" "jlt-commons/docs-engine"
                                     [(pin :dep "io.github.jlt-commons/lib" :tag nil :resolved "v0.1.0")])])
                       (opts))]
    (is (= 1 (count (:runs p))))
    (is (= :pins (:lane (first (:runs p)))))
    (is (= 2 (count (:notes (first (:runs p))))))))

(deftest plan-class-b-skipped-test
  (is (= {:runs [] :skipped [{:from "jolt-lang/time" :to "jlt-commons/docs-engine"
                              :reason "bare sha between tags"}]}
         (ripple/plan (graph [(edge "jolt-lang/time" "jlt-commons/docs-engine"
                                    [(pin :tag nil :resolved nil)])])
                      (opts)))))

(deftest plan-skip-reasons-test
  (are [to config reason]
       (= [{:from "jolt-lang/time" :to to :reason reason}]
          (:skipped (ripple/plan (graph [(edge "jolt-lang/time" to [(pin)])])
                                 (opts :config config))))
    "jolt-lang/x"            cfg                                "jolt-lang dependent (P5)"
    "jlt-commons/other"      cfg                                "not opted in"
    "jlt-commons/docs-engine" {"docs-engine" {:error "boom"}}   "not opted in"))

(deftest plan-held-both-directions-test
  (let [hold (ripple/hold-ids {:hold ["JLT-COMMONS/WRIT"]})
        p    (ripple/plan (graph [(edge "jlt-commons/writ" "jlt-commons/a" [(pin)])
                                  (edge "jolt-lang/time" "jlt-commons/writ" [(pin)])])
                          (opts :hold hold))]
    (is (= [] (:runs p)))
    (is (= [{:from "jlt-commons/writ" :to "jlt-commons/a" :reason "held"}
            {:from "jolt-lang/time" :to "jlt-commons/writ" :reason "held"}]
           (:skipped p)))))

(deftest changed-repos-test
  (let [mk (fn [tag] (ripple/plan (graph [(edge "jolt-lang/time" "jlt-commons/docs-engine"
                                                [(pin)] tag)]
                                         [time-lib])
                                  (opts)))
        empty-plan {:runs [] :skipped []}]
    (is (= [] (ripple/changed-repos (mk "v1") (mk "v1"))))
    (is (= ["docs-engine"] (ripple/changed-repos (mk "v1") (mk "v2"))))
    (is (= [] (ripple/changed-repos (mk "v1") empty-plan)))
    (is (= ["docs-engine"] (ripple/changed-repos empty-plan (mk "v1"))))))

(deftest changed-repos-ignores-wave-notes-test
  (let [run  (fn [note] {:runs [{:repo "a" :lane :deps :focus ["d"] :notes [note]}]})
        base {:from "jolt-lang/time" :tag "v1" :wave 1 :waves 2}]
    (is (= [] (ripple/changed-repos (run base) (run (assoc base :wave 2 :waves 3)))))
    (is (= ["a"] (ripple/changed-repos (run base) (run (assoc base :tag "v2")))))))

(deftest changed-repos-pins-then-deps-test
  (is (= ["a"] (ripple/changed-repos {:runs [{:repo "a" :lane :pins :focus [] :notes []}]}
                                     {:runs [{:repo "a" :lane :deps :focus ["d"] :notes []}]}))))
