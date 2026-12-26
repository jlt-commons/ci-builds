(ns fleet.cli-test
  "9a review fix (c): the CLI layer writes no files on malformed input."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleet.automerge :as automerge]
            [fleet.bump :as bump]
            [fleet.cli :as cli])
  (:import (java.io StringWriter)))

(def ^:private fx "test/fixtures/status/")

(defn- tmp-dir [] (str (fs/create-temp-dir)))

(defn- run
  "Call f with stdout and stderr captured; {:rc :out :err}."
  [f]
  (let [o (StringWriter.) e (StringWriter.)
        rc (binding [*out* o *err* e] (f))]
    {:rc rc :out (str o) :err (str e)}))

(defn- status-args [dir & {:as over}]
  (let [m (merge {"--prev-status"  (str dir "/none-status.json")
                  "--prev-history" (str dir "/none-history.json")
                  "--own-pin"      (str fx "own-pin.json")
                  "--uncovered"    (str fx "uncovered.json")
                  "--latest"       "0.8.27"
                  "--nightly-json" "null"
                  "--canary-run"   "https://example/run/1"
                  "--now"          "2026-11-20T02:00:00Z"
                  "--out-dir"      (str dir "/out")}
                 over)]
    (vec (mapcat identity (remove (comp nil? val) m)))))

(defn- nothing-written? [dir] (not (fs/exists? (str dir "/out"))))

(defn- write! [dir name text] (spit (str dir "/" name) text) (str dir "/" name))

(deftest status-writes-both-files-on-good-input
  (let [d (tmp-dir)
        r (run #(cli/status-main (concat (status-args d) [(str fx "results-latest.json")])))]
    (is (= 0 (:rc r)))
    (is (fs/exists? (str d "/out/status.json")))
    (is (fs/exists? (str d "/out/history.json")))))

(deftest status-writes-nothing-on-malformed-input
  (testing "unparsable own-pin JSON"
    (let [d (tmp-dir)
          r (run #(cli/status-main (status-args d "--own-pin" (write! d "bad.json" "[{"))))]
      (is (= 1 (:rc r)))
      (is (nothing-written? d))))
  (testing "own-pin of the wrong shape"
    (let [d (tmp-dir)
          r (run #(cli/status-main (status-args d "--own-pin" (write! d "op.json" "{\"a\":1}"))))]
      (is (= 1 (:rc r)))
      (is (str/includes? (:err r) "malformed own-pin"))
      (is (nothing-written? d))))
  (testing "a results file with an unknown result"
    (let [d (tmp-dir)
          f (write! d "res.json" "{\"requested\":\"0.8.27\",\"projects\":[{\"name\":\"a\",\"result\":\"bogus\"}]}")
          r (run #(cli/status-main (concat (status-args d) [f])))]
      (is (= 1 (:rc r)))
      (is (str/includes? (:err r) "malformed results"))
      (is (nothing-written? d))))
  (testing "a missing results file"
    (let [d (tmp-dir)
          r (run #(cli/status-main (concat (status-args d) [(str d "/missing.json")])))]
      (is (= 1 (:rc r)))
      (is (nothing-written? d))))
  (testing "a previous status that is not an object"
    (let [d (tmp-dir)
          r (run #(cli/status-main (status-args d "--prev-status" (write! d "ps.json" "[1]"))))]
      (is (= 1 (:rc r)))
      (is (str/includes? (:err r) "malformed prev status"))
      (is (nothing-written? d))))
  (testing "an unparsable --nightly-json"
    (let [d (tmp-dir)
          r (run #(cli/status-main (status-args d "--nightly-json" "{nope")))]
      (is (= 1 (:rc r)))
      (is (nothing-written? d)))))

(deftest status-usage-errors-exit-2-and-write-nothing
  (let [d (tmp-dir)]
    (doseq [args [(status-args d "--latest" nil)
                  (status-args d "--bogus" "x")
                  (conj (status-args d) "--now")]]
      (let [r (run #(cli/status-main args))]
        (is (= 2 (:rc r)))
        (is (str/includes? (:err r) "usage"))
        (is (nothing-written? d))))))

(deftest refresh-writes-nothing-on-malformed-input
  (let [env  {"LATEST" "0.8.27" "NIGHTLY_JSON" "null" "CANARY_RUN" "https://example/run/1"}
        fleet (fn [d] (write! d "fleet.json" "{\"projects\":[],\"excluded\":{}}"))
        gh   {:get-json (fn [_] (throw (ex-info "no" {:status 404})))
              :get-raw (fn [_] (throw (ex-info "no" {:status 404})))
              :get-paginated (fn [_] [])}]
    (testing "a results file of the wrong shape"
      (let [d (tmp-dir)
            f (write! d "res.json" "{\"requested\":1}")
            r (run #(cli/refresh-main [(str d "/out") f] (assoc env "FLEET_JSON" (fleet d)) {:gh gh}))]
        (is (= 1 (:rc r)))
        (is (nothing-written? d))))
    (testing "an unparsable results file"
      (let [d (tmp-dir)
            f (write! d "res.json" "{[")
            r (run #(cli/refresh-main [(str d "/out") f] (assoc env "FLEET_JSON" (fleet d)) {:gh gh}))]
        (is (= 1 (:rc r)))
        (is (nothing-written? d))))
    (testing "an unparsable NIGHTLY_JSON"
      (let [d (tmp-dir)
            r (run #(cli/refresh-main [(str d "/out")] (assoc env "FLEET_JSON" (fleet d) "NIGHTLY_JSON" "{x") {:gh gh}))]
        (is (= 1 (:rc r)))
        (is (nothing-written? d))))
    (testing "a collector failure"
      (let [d (tmp-dir)
            bad (assoc gh :get-paginated (fn [_] (throw (ex-info "boom" {}))))
            r (run #(cli/refresh-main [(str d "/out")] (assoc env "FLEET_JSON" (fleet d)) {:gh bad}))]
        (is (= 1 (:rc r)))
        (is (nothing-written? d))))
    (testing "good input still writes both files"
      (let [d (tmp-dir)
            r (run #(cli/refresh-main [(str d "/out")] (assoc env "FLEET_JSON" (fleet d)) {:gh gh}))]
        (is (= 0 (:rc r)))
        (is (fs/exists? (str d "/out/status.json")))))))

(deftest fanout-rejects-extra-arguments
  (let [r (run #(cli/fanout-main ["0.8.27" "extra"] {} {}))]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "usage: fanout [version]"))))

(deftest fanout-without-a-fleet-file-exits-1-with-one-line
  (let [r (run #(cli/fanout-main ["0.8.27"] {"FLEET_JSON" "/nonexistent/fleet.json"} {}))]
    (is (= 1 (:rc r)))
    (is (str/includes? (:err r) "fanout: cannot read /nonexistent/fleet.json"))))

(deftest refresh-without-latest-asks-the-client-and-strips-the-v
  (let [d    (tmp-dir)
        asked (atom [])
        gh   {:get-json (fn [path]
                          (swap! asked conj path)
                          (if (= "repos/jolt-lang/jolt/releases/latest" path)
                            {:tag_name "v0.9.4"}
                            (throw (ex-info "no" {:status 404}))))
              :get-raw (fn [_] (throw (ex-info "no" {:status 404})))
              :get-paginated (fn [_] [])}
        env  {"NIGHTLY_JSON" "null" "CANARY_RUN" "https://example/run/1"
              "FLEET_JSON" (write! d "fleet.json" "{\"projects\":[],\"excluded\":{}}")}
        r    (run #(cli/refresh-main [(str d "/out")] env {:gh gh}))]
    (is (= 0 (:rc r)))
    (is (= ["repos/jolt-lang/jolt/releases/latest"] @asked))
    (is (str/includes? (slurp (str d "/out/status.json")) "0.9.4"))
    (is (not (str/includes? (slurp (str d "/out/status.json")) "v0.9.4")))))

(deftest refresh-with-latest-set-does-not-ask
  (let [d   (tmp-dir)
        gh  {:get-json (fn [path] (throw (ex-info (str "unexpected " path) {:status 404})))
             :get-raw (fn [_] (throw (ex-info "no" {:status 404})))
             :get-paginated (fn [_] [])}
        env {"LATEST" "0.8.27" "NIGHTLY_JSON" "null" "CANARY_RUN" "x"
             "FLEET_JSON" (write! d "fleet.json" "{\"projects\":[],\"excluded\":{}}")}
        r   (run #(cli/refresh-main [(str d "/out")] env {:gh gh}))]
    (is (= 0 (:rc r)))))

;; Task 11: fleet:plan and fleet:report.

(defn- canary-gh
  "A client answering the jolt-lang reads, and recording issue writes."
  [writes & {:keys [issues] :or {issues []}}]
  (let [answers {"repos/jolt-lang/jolt/releases/latest" {:tag_name "v0.8.27"}
                 "repos/jolt-lang/jolt/releases/tags/vnightly" {:published_at "2026-11-19T21:30:15Z"}
                 "repos/jolt-lang/jolt/git/refs/tags/vnightly" {:object {:sha "dd3c4a4b00"}}
                 "repos/jolt-lang/jolt/git/refs/tags/v0.8.27" {:object {:sha "9b768395ff"}}}]
    {:get-json      (fn [p] (or (get answers p) (throw (ex-info "unexpected" {:path p}))))
     :get-paginated (fn [_] issues)
     :post-json     (fn [p d] (swap! writes conj [:post p d]) {:number 1})
     :patch-json    (fn [p d] (swap! writes conj [:patch p d]) {})}))

(defn- kv [text] (into {} (map #(str/split % #"=" 2)) (str/split-lines text)))

(deftest plan-writes-the-job-outputs-to-github-output
  (let [d   (tmp-dir)
        out (str d "/out")
        r   (run #(cli/plan-main [] {"EVENT" "workflow_dispatch" "REQUESTED" "" "GITHUB_OUTPUT" out
                                     "GITHUB_REPOSITORY" "o/ci"}
                                 {:gh (canary-gh (atom []))}))
        o   (kv (slurp out))]
    (is (= 0 (:rc r)))
    (is (= "0.8.27" (o "latest")))
    (is (= "true" (o "proceed")))
    (is (= "manual run, gates skipped" (o "reason")))
    (is (= #{"latest" "versions" "nightly" "nightly_json" "key" "tried_key" "proceed" "reason"} (set (keys o))))
    (is (str/starts-with? (o "versions") "[\"0.8.27\""))))

(deftest plan-final-writes-proceed
  (let [d   (tmp-dir)
        out (str d "/out")
        r   (run #(cli/plan-main ["--final"] {"INTERVAL_OK" "true" "ALREADY_GREEN" "true" "REASON" "due"
                                              "KEY" "canary-green-0.8.27" "GITHUB_OUTPUT" out} {}))]
    (is (= 0 (:rc r)))
    (is (= "proceed=false\n" (slurp out)))
    (is (str/includes? (:out r) "SKIPPING: canary-green-0.8.27 already passed"))))

(deftest plan-final-an-already-tried-hit-gates-the-tick
  (let [d   (tmp-dir)
        out (str d "/out")
        r   (run #(cli/plan-main ["--final"] {"INTERVAL_OK" "true" "ALREADY_GREEN" "false" "ALREADY_TRIED" "true"
                                              "REASON" "due" "KEY" "k" "GITHUB_OUTPUT" out} {}))]
    (is (= 0 (:rc r)))
    (is (= "proceed=false\n" (slurp out)))
    (is (str/includes? (:out r) "SKIPPING: already tried in this window"))))

(deftest plan-usage-error
  (is (= 2 (:rc (run #(cli/plan-main ["--nope"] {} {}))))))

(deftest report-reads-every-results-file-and-opens-an-issue-for-a-failure
  (let [d      (tmp-dir)
        _      (fs/create-dirs (str d "/results/results-0.8.27"))
        _      (fs/create-dirs (str d "/results/results-nightly"))
        _      (spit (str d "/results/results-0.8.27/results.json")
                     "{\"requested\":\"0.8.27\",\"projects\":[{\"name\":\"a\",\"result\":\"pass\"}]}")
        _      (spit (str d "/results/results-nightly/results.json")
                     "{\"requested\":\"nightly\",\"projects\":[{\"name\":\"a\",\"result\":\"fail\"}]}")
        writes (atom [])
        r      (run #(cli/report-main [(str d "/results")]
                                      {"GITHUB_REPOSITORY" "o/ci" "VERSIONS" "[\"0.8.27\",\"nightly\"]"
                                       "RUN_URL" "https://x/run/1" "RESULT" "failure" "GITHUB_RUN_ID" "1"}
                                      {:gh (canary-gh writes)}))]
    (is (= 0 (:rc r)))
    (is (= 1 (count @writes)))
    (is (str/includes? (:body (nth (first @writes) 2)) "**Failing:** a (nightly)"))))

(deftest report-names-the-project-when-only-one-version-was-tested
  ;; download-artifact unpacks a single match straight into its path, with no
  ;; results-<version> directory around it.
  (let [d (tmp-dir) writes (atom [])]
    (fs/create-dirs (str d "/results"))
    (spit (str d "/results/results.json")
          "{\"requested\":\"0.8.37\",\"projects\":[{\"name\":\"a\",\"result\":\"fail\"}]}")
    (let [r (run #(cli/report-main [(str d "/results")]
                                   {"GITHUB_REPOSITORY" "o/ci" "VERSIONS" "[\"0.8.37\"]"
                                    "RUN_URL" "https://x/run/1" "RESULT" "failure" "GITHUB_RUN_ID" "1"}
                                   {:gh (canary-gh writes)}))]
      (is (= 0 (:rc r)))
      (is (str/includes? (:body (nth (first @writes) 2)) "**Failing:** a (0.8.37)")))))

(deftest report-with-no-results-dir-and-a-green-fleet-does-nothing
  (let [writes (atom [])
        r      (run #(cli/report-main [(str (tmp-dir) "/results")]
                                      {"GITHUB_REPOSITORY" "o/ci" "VERSIONS" "[]" "RUN_URL" "u" "RESULT" "success"}
                                      {:gh (canary-gh writes)}))]
    (is (= 0 (:rc r)))
    (is (= [] @writes))))

(deftest report-needs-its-environment
  (let [r (run #(cli/report-main [] {} {}))]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "GITHUB_REPOSITORY is required"))))

;; R29: a junk variable warns and falls back, never stops the plan.

(defn- plan-out [env]
  (let [d (tmp-dir) out (str d "/out")
        r (run #(cli/plan-main [] (assoc env "GITHUB_OUTPUT" out "GITHUB_REPOSITORY" "o/ci")
                               {:gh (canary-gh (atom []))}))]
    (assoc r :o (when (fs/exists? out) (kv (slurp out))))))

(deftest plan-manual-dispatch-ignores-a-junk-interval
  (let [r (plan-out {"EVENT" "workflow_dispatch" "INTERVAL_HOURS" "soon"})]
    (is (= 0 (:rc r)))
    (is (= "true" (get-in r [:o "proceed"])))
    (is (not (str/includes? (:out r) "::warning::")))))

(deftest plan-schedule-with-a-junk-interval-warns-and-uses-zero
  (let [r (plan-out {"EVENT" "schedule" "INTERVAL_HOURS" "soon"})]
    (is (= 0 (:rc r)))
    (is (str/includes? (:out r) "::warning::CANARY_INTERVAL_HOURS is not a whole number of hours, using 0"))
    (is (not (str/includes? (:out r) "soon")))
    (is (= "no interval gate" (get-in r [:o "reason"])))))

(deftest plan-schedule-writes-a-tried-key-with-the-retry-window
  ;; The fake vnightly is from 2026-11-19, so lift the 48h age limit or the
  ;; nightly drops out of the version set once that date is two days past.
  (let [r (plan-out {"EVENT" "schedule" "RETRY_HOURS" "3" "NIGHTLY_MAX_AGE_HOURS" "1000000"})]
    (is (re-matches #"canary-tried-0\.8\.27-nightly-\d+-\d+" (get-in r [:o "tried_key"])))
    (is (= 0 (:rc r))))
  (testing "junk warns without echoing the value, and falls back to 6"
    (let [r (plan-out {"EVENT" "schedule" "RETRY_HOURS" "soon"})]
      (is (str/includes? (:out r) "::warning::CANARY_RETRY_HOURS is not a whole number of hours, using 6"))
      (is (not (str/includes? (:out r) "soon"))))))

(deftest plan-junk-max-age-warns-and-uses-48
  (let [r (plan-out {"EVENT" "workflow_dispatch" "NIGHTLY_MAX_AGE_HOURS" "x"})]
    (is (= 0 (:rc r)))
    (is (str/includes? (:out r) "::warning::NIGHTLY_MAX_AGE_HOURS is not a whole number of hours, using 48"))
    (is (= "true" (get-in r [:o "proceed"])))))

(defn- deps-gh
  "One page per org: a in jlt-commons, b in jolt-lang pinning a."
  []
  {:post-json (fn [_ {:keys [variables]}]
                (let [node (fn [n deps] {:name n :url (str "https://github.com/x/" n)
                                         :defaultBranchRef {:target {:oid (apply str (repeat 40 "f"))}}
                                         :deps {:text deps} :refs {:nodes []}})]
                  {:data {:organization
                          {:repositories
                           {:pageInfo {:hasNextPage false}
                            :nodes (if (= "jlt-commons" (:org variables))
                                     [(node "a" "{}")]
                                     [(node "b" "{:deps {io.github.jlt-commons/a {:git/sha \"ffff\"}}}")])}}}}))
   :get-json (fn [p] (throw (ex-info (str "unexpected " p) {})))})

(deftest deps-writes-the-graph
  (let [d (tmp-dir)
        f (str d "/deps.json")
        r (run #(cli/deps-main ["--out" f] {} {:gh (deps-gh)}))
        g (cheshire.core/parse-string (slurp f) true)]
    (is (= 0 (:rc r)))
    (is (= ["jlt-commons/a" "jolt-lang/b"] (map :id (:libraries g))))
    (is (= [{:from "jlt-commons/a" :to "jolt-lang/b" :state "current"}]
           (map #(select-keys % [:from :to :state]) (:edges g))))))

(deftest deps-main-passes-fleet-json-untagged
  (let [d  (tmp-dir)
        ff (str d "/fleet.json")
        _  (spit ff "{\"untagged\": {\"jlt-commons/u\": \"a reason\"}}")
        gh {:post-json (fn [_ {:keys [variables]}]
                         (let [node (fn [n deps] {:name n :url (str "https://github.com/x/" n)
                                                  :defaultBranchRef {:target {:oid (apply str (repeat 40 "f"))}}
                                                  :deps {:text deps} :refs {:nodes []}})]
                           {:data {:organization
                                   {:repositories
                                    {:pageInfo {:hasNextPage false}
                                     :nodes (if (= "jlt-commons" (:org variables))
                                              [(node "u" "{}")]
                                              [(node "d" "{:deps {io.github.jlt-commons/u {:git/sha \"6666666\"}}}")])}}}}))
            :get-json (fn [p] (throw (ex-info (str "unexpected " p) {})))}
        r  (run #(cli/deps-main [] {"FLEET_JSON" ff} {:gh gh}))]
    (is (= 0 (:rc r)))
    (let [g (cheshire.core/parse-string (:out r) true)]
      (is (= ["untagged"] (map :state (:edges g))))
      (is (= ["untagged"] (map :state (mapcat :pins (:edges g)))))
      (is (= [] (:ready g))))))

(deftest deps-publish-passes-fleet-json-untagged-to-the-rebuild
  (let [d  (tmp-dir)
        ff (str d "/fleet.json")
        _  (spit ff "{\"untagged\": {\"jlt-commons/u\": \"r\"}}")
        gh {:post-json (fn [_ {:keys [variables]}]
                         (let [node (fn [n deps] {:name n :url (str "https://github.com/x/" n)
                                                  :defaultBranchRef {:target {:oid (apply str (repeat 40 "f"))}}
                                                  :deps {:text deps} :refs {:nodes []}})]
                           {:data {:organization
                                   {:repositories
                                    {:pageInfo {:hasNextPage false}
                                     :nodes (if (= "jlt-commons" (:org variables))
                                              [(node "u" "{}")]
                                              [(node "d" "{:deps {io.github.jlt-commons/u {:git/sha \"6666666\"}}}")])}}}}))
            :get-json (fn [p] (throw (ex-info (str "unexpected " p) {})))}
        out (str d "/out")
        r  (with-redefs [fleet.publish/publish! (fn [{:keys [rebuild]}]
                                                  (rebuild {:out-dir out})
                                                  {:result :published :attempt 1})]
             (run #(cli/deps-publish-main [out] {"FLEET_JSON" ff} {:gh gh})))
        g  (cheshire.core/parse-string (slurp (str out "/deps.json")) true)]
    (is (= 0 (:rc r)))
    (is (= ["untagged"] (map :state (mapcat :pins (:edges g)))))))

(deftest deps-prints-to-stdout-without-out
  (let [r (run #(cli/deps-main [] {} {:gh (deps-gh)}))]
    (is (= 0 (:rc r)))
    (is (str/includes? (:out r) "\"jolt-lang/b\""))))

(deftest deps-usage-error
  (is (= 2 (:rc (run #(cli/deps-main ["--bogus"] {} {:gh (deps-gh)}))))))

(deftest deps-unchanged-ignores-generated-at-within-a-day
  (let [g {:schema 1 :libraries [{:id "a"}]}]
    (is (cli/deps-unchanged? (assoc g :generated_at "2026-11-20T00:00:00Z")
                             (assoc g :generated_at "2026-11-20T10:00:00Z")))
    (is (not (cli/deps-unchanged? (assoc g :generated_at "2026-11-19T00:00:00Z")
                                  (assoc g :generated_at "2026-11-20T10:00:00Z")))
        "a day-old file is rewritten so its age keeps meaning the job runs")
    (is (not (cli/deps-unchanged? (assoc g :generated_at "2026-11-20T00:00:00Z")
                                  (assoc g :generated_at "2026-11-20T00:00:01Z" :libraries []))))))

;;; ------------------------------------------------------------- bump sweep

(defn- bump-fleet-file []
  (let [f (str (tmp-dir) "/fleet.json")]
    (spit f "{\"projects\":[],\"bump\":{\"ebb\":{\"reviewers\":[\"alice\"]},\"nobody\":{}}}")
    f))

(defn- bump-env [& {:as over}]
  (let [d (tmp-dir)
        s (str d "/status.json")]
    (spit s "{\"projects\":[]}")
    (merge {"FLEET_JSON" (bump-fleet-file) "GH_TOKEN" "tok" "STATUS_JSON" s
            "BOT_LOGIN" "bot" "BOT_ID" "42" "YEESUN_SHA" "abc1234"
            "WRITE_AUTH" "Authorization: basic W" "READ_AUTH" "Authorization: basic R"
            "RUNNER_TEMP" d}
           over)))

(defn- run-bump
  "Run bump-main with bump-repo! redefined; {:rc :out :err :ctx :calls}."
  [args env result]
  (let [seen (atom [])
        r (with-redefs [bump/bump-repo! (fn [ctx repo lane] (swap! seen conj [ctx repo lane])
                                          (if (map? result) (assoc result :lane lane) result))]
            (run #(cli/bump-main args env {:gh {}})))]
    (assoc r :ctx (ffirst @seen) :calls @seen)))

(deftest bump-repos-prints-the-matrix
  (let [r (run #(cli/bump-repos-main [] {"FLEET_JSON" (bump-fleet-file) "REPOS" ""} {}))]
    (is (= 0 (:rc r)))
    (is (= ["ebb" "nobody"] (cheshire.core/parse-string (str/trim (:out r)))))))

(deftest bump-repos-unknown-repo-exits-2
  (let [r (run #(cli/bump-repos-main [] {"FLEET_JSON" (bump-fleet-file) "REPOS" "ebb,zzz"} {}))]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "unknown repos in request: zzz"))
    (is (= "" (:out r)))))

(deftest bump-main-needs-exactly-one-repo
  (is (= 2 (:rc (run-bump [] (bump-env) {}))))
  (is (= 2 (:rc (run-bump ["a" "b"] (bump-env) {}))))
  (is (empty? (:calls (run-bump [] (bump-env) {})))))

(deftest bump-main-missing-env-exits-2-naming-only-the-variable
  (doseq [k ["GH_TOKEN" "BOT_LOGIN" "BOT_ID" "YEESUN_SHA" "WRITE_AUTH" "READ_AUTH" "STATUS_JSON"]]
    (let [r (run-bump ["ebb"] (dissoc (bump-env) k) {})]
      (is (= 2 (:rc r)) k)
      (is (str/includes? (:err r) k))
      (is (not (str/includes? (:err r) "Authorization")))
      (is (empty? (:calls r))))))

(deftest bump-main-unknown-repo-exits-2-without-calling-bump
  (let [r (run-bump ["nope"] (bump-env) {})]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "unknown repo"))
    (is (empty? (:calls r)))))

(deftest bump-main-builds-the-ctx
  (let [r (run-bump ["ebb"] (bump-env "DRY_RUN" "true") {:repo "ebb" :outcome :dry-run})
        c (:ctx r)]
    (is (= 0 (:rc r)))
    (is (= "jlt-commons" (:owner c)))
    (is (= {:login "bot" :id "42"} (:bot c)))
    (is (true? (:dry-run? c)))
    (is (= [:jolt :deps] (mapv #(nth % 2) (:calls r))))
    (is (= {"ebb" {:reviewers ["alice"] :automerge false} "nobody" {:error "no reviewers in fleet.json bump.<repo>"}}
           (:config c)))
    (is (= ["clojure" "-Sdeps"
            "{:aliases {:yeesun {:replace-deps {io.github.jlt-commons/yeesun {:git/sha \"abc1234\"}} :replace-paths []}}}"
            "-M:yeesun" "-m" "antq.core"]
           (:antq-cmd c)))
    (is (= {"GIT_CONFIG_COUNT" "1"
            "GIT_CONFIG_KEY_0" "http.https://github.com/.extraheader"
            "GIT_CONFIG_VALUE_0" "Authorization: basic W"
            "GIT_TERMINAL_PROMPT" "0"}
           (:write-env c)))
    (is (= {"GIT_CONFIG_COUNT" "2"
            "GIT_CONFIG_KEY_0" "http.https://github.com/.extraheader"
            "GIT_CONFIG_VALUE_0" "Authorization: basic R"
            "GIT_CONFIG_KEY_1" "url.https://github.com/.insteadOf"
            "GIT_CONFIG_VALUE_1" "git@github.com:"
            "GIT_TERMINAL_PROMPT" "0"}
           (:read-env c)))
    (is (= {:projects []} (:status c)))
    (is (string? (:work-dir c)))))

(deftest bump-main-real-run-only-for-the-word-false
  (doseq [v [nil "" "  " "true" "1" "TRUE" "False" "flase"]]
    (let [env (cond-> (bump-env) v (assoc "DRY_RUN" v))]
      (is (true? (:dry-run? (:ctx (run-bump ["ebb"] env {:outcome :no-change})))) (pr-str v))))
  (is (false? (:dry-run? (:ctx (run-bump ["ebb"] (bump-env "DRY_RUN" "false") {:outcome :no-change}))))))

(deftest bump-main-warns-on-stderr-when-a-repo-is-skipped
  (let [r (run-bump ["ebb"] (bump-env) {:repo "ebb" :outcome :skipped :reason "repo is archived"})]
    (is (= 0 (:rc r)))
    (is (str/includes? (:err r) "::warning::bump ebb (jolt): repo is archived"))
    (is (str/includes? (:err r) "::warning::bump ebb (deps): repo is archived"))
    (is (not (str/includes? (:err r) "basic")))
    (is (= 2 (count (str/split-lines (str/trim (:out r))))))
    (is (not (str/includes? (:out r) "::warning"))))
  (is (not (str/includes? (:err (run-bump ["ebb"] (bump-env) {:repo "ebb" :outcome :no-change})) "::warning"))))

(deftest bump-main-owner-and-work-dir-overrides
  (let [c (:ctx (run-bump ["ebb"] (bump-env "OWNER" "me" "RUNNER_TEMP" "/x/y") {:outcome :no-change}))]
    (is (= "me" (:owner c)))
    (is (= "/x/y" (:work-dir c)))))

(deftest bump-main-prints-a-json-line-per-lane-and-maps-exit-codes
  (doseq [[outcome rc] [[:opened 0] [:skipped 0] [:no-change 0] [:refreshed 0] [:failed 1]]]
    (let [res {:repo "ebb" :outcome outcome :reason "r" :pr-url nil}
          r   (run-bump ["ebb"] (bump-env) res)]
      (is (= rc (:rc r)) (str outcome))
      (is (= [{"repo" "ebb" "lane" "jolt" "outcome" (name outcome) "reason" "r" "pr-url" nil}
              {"repo" "ebb" "lane" "deps" "outcome" (name outcome) "reason" "r" "pr-url" nil}]
             (mapv cheshire.core/parse-string (str/split-lines (str/trim (:out r))))))))
  (let [seen (atom 0)
        r (with-redefs [bump/bump-repo! (fn [_ _ lane] (swap! seen inc)
                                          {:repo "ebb" :lane lane
                                           :outcome (if (= :jolt lane) :failed :opened)})]
            (run #(cli/bump-main ["ebb"] (bump-env) {:gh {}})))]
    (is (= 1 (:rc r)) "one failed lane fails the step")
    (is (= 2 @seen) "the deps lane still runs after the jolt lane fails")))

(deftest bump-main-output-never-holds_the_tokens
  (let [r (run-bump ["ebb"] (bump-env) {:repo "ebb" :outcome :opened})]
    (is (not (str/includes? (str (:out r) (:err r)) "basic")))
    (is (not (str/includes? (str (:out r) (:err r)) "tok")))))

(deftest bump-main-keeps-stdout-to-the-json-line
  (let [res {:repo "ebb" :outcome :dry-run :reason nil :pr-url nil}
        r (with-redefs [bump/bump-repo! (fn [_ _ _] (println "diff line 1") (println "PR body") res)]
            (run #(cli/bump-main ["ebb"] (bump-env "DRY_RUN" "true") {:gh {}})))]
    (is (= 0 (:rc r)))
    (is (= 2 (count (str/split-lines (str/trim (:out r))))))
    (is (= {"repo" "ebb" "outcome" "dry-run" "reason" nil "pr-url" nil}
           (cheshire.core/parse-string (first (str/split-lines (:out r))))))
    (is (str/includes? (:err r) "diff line 1"))
    (is (str/includes? (:err r) "PR body"))))

(deftest bump-main-rejects-a-malformed-yeesun-sha
  (doseq [v ["main" "abc12" "ABCDEF1" (apply str (repeat 41 "a")) "abc1234\"}} x"]]
    (let [r (run-bump ["ebb"] (bump-env "YEESUN_SHA" v) {})]
      (is (= 2 (:rc r)) v)
      (is (str/includes? (:err r) "YEESUN_SHA"))
      (is (not (str/includes? (:err r) v)))
      (is (empty? (:calls r)))))
  (is (= 0 (:rc (run-bump ["ebb"] (bump-env "YEESUN_SHA" "abcdef1") {:outcome :no-change})))))

(deftest bump-trigger-ready-when-a-project-passed-latest
  (let [d (tmp-dir)
        out (str d "/out.txt")
        r (run #(cli/bump-trigger-main [] {"STATUS_JSON" "test/fixtures/bump/status.json"
                                           "LATEST" "v0.8.32" "GITHUB_OUTPUT" out} {}))]
    (is (= 0 (:rc r)))
    (is (= "ready=true\npassed=[\"ebb\"]\n" (slurp out)))
    (is (str/includes? (:err r) "READY: the canary passed jolt v0.8.32 for ebb"))))

(deftest bump-trigger-not-ready-before-any-pass
  (let [r (run #(cli/bump-trigger-main [] {"STATUS_JSON" "test/fixtures/bump/status.json"
                                           "LATEST" "0.8.33"} {}))]
    (is (= 0 (:rc r)))
    (is (= "ready=false\npassed=[]\n" (:out r)))
    (is (str/includes? (:err r) "NOT READY"))))

(deftest bump-trigger-missing-status-exits-1
  (let [d (tmp-dir)
        out (str d "/out.txt")
        r (run #(cli/bump-trigger-main [] {"STATUS_JSON" (str d "/nope.json")
                                           "LATEST" "0.8.32" "GITHUB_OUTPUT" out} {}))]
    (is (= 1 (:rc r)))
    (is (str/includes? (:err r) "bump-trigger:"))
    (is (not (fs/exists? out)))))

;;; ---------------------------------------------------------- automerge

(defn- automerge-fleet-file []
  (let [f (str (tmp-dir) "/fleet.json")]
    (spit f (str "{\"projects\":[],\"bump\":{\"ebb\":{\"reviewers\":[\"alice\"],\"automerge\":true},"
                 "\"glitter\":{\"reviewers\":[\"alice\"]},\"nobody\":{}}}"))
    f))

(deftest bump-repos-automerge-lists-only-opted-in-repos
  (let [env {"FLEET_JSON" (automerge-fleet-file) "REPOS" ""}]
    (is (= ["ebb"] (cheshire.core/parse-string
                    (str/trim (:out (run #(cli/bump-repos-main ["--automerge"] env {})))))))
    (is (= ["ebb" "glitter" "nobody"]
           (cheshire.core/parse-string (str/trim (:out (run #(cli/bump-repos-main [] env {})))))))))

(defn- automerge-env [& {:as over}]
  (let [s (str (tmp-dir) "/status.json")]
    (spit s "{\"projects\":[]}")
    (merge {"FLEET_JSON" (automerge-fleet-file) "GH_TOKEN" "tok" "BOT_LOGIN" "bot" "STATUS_JSON" s}
           over)))

(defn- run-automerge [args env result]
  (let [seen (atom [])
        r (with-redefs [automerge/merge-repo! (fn [ctx repo] (swap! seen conj [ctx repo]) result)]
            (run #(cli/automerge-main args env {:gh {} :now-ms 5})))]
    (assoc r :ctx (ffirst @seen) :calls @seen)))

(deftest automerge-main-builds-the-ctx-and-is-a-dry-run-by-default
  (let [r (run-automerge ["ebb"] (automerge-env) {:repo "ebb" :outcome :dry-run})
        c (:ctx r)]
    (is (= 0 (:rc r)))
    (is (= "jlt-commons" (:owner c)))
    (is (= {:login "bot"} (:bot c)))
    (is (= 5 (:now-ms c)))
    (is (true? (:dry-run? c)))
    (is (true? (get-in c [:config "ebb" :automerge])))
    (is (= {:projects []} (:status c))))
  (is (false? (:dry-run? (:ctx (run-automerge ["ebb"] (automerge-env "DRY_RUN" "false") {:outcome :none}))))))

(deftest automerge-main-exit-codes-and-warnings
  (doseq [[outcome rc warn?] [[:merged 0 false] [:none 0 false] [:waiting 0 false]
                              [:refused 0 true] [:blocked 0 true] [:failed 1 false]]]
    (let [r (run-automerge ["ebb"] (automerge-env) {:repo "ebb" :outcome outcome :reason "why"})]
      (is (= rc (:rc r)) (str outcome))
      (is (= warn? (str/includes? (:err r) "::warning::automerge ebb: why")) (str outcome))
      (is (= (name outcome) (get (cheshire.core/parse-string (str/trim (:out r))) "outcome"))))))

(deftest automerge-main-usage-errors
  (doseq [k ["GH_TOKEN" "BOT_LOGIN" "STATUS_JSON"]]
    (let [r (run-automerge ["ebb"] (dissoc (automerge-env) k) {})]
      (is (= 2 (:rc r)) k)
      (is (str/includes? (:err r) k))
      (is (empty? (:calls r)))))
  (is (= 2 (:rc (run-automerge [] (automerge-env) {}))))
  (let [r (run-automerge ["nope"] (automerge-env) {})]
    (is (= 2 (:rc r)))
    (is (empty? (:calls r)))))

(deftest bump-lanes-env
  (let [lanes (fn [v] (let [r (run-bump ["ebb"] (cond-> (bump-env) v (assoc "LANES" v)) {:outcome :no-change})]
                        [(:rc r) (mapv #(nth % 2) (:calls r)) (:err r)]))]
    (is (= [0 [:jolt :deps]] (take 2 (lanes nil))))
    (is (= [0 [:jolt :deps]] (take 2 (lanes "  "))))
    (is (= [0 [:pins]] (take 2 (lanes "pins"))))
    (is (= [0 [:deps :pins]] (take 2 (lanes " deps , pins,deps"))))
    (let [[rc calls err] (lanes "bogus")]
      (is (= 2 rc))
      (is (empty? calls))
      (is (str/includes? err "bump: unknown lane bogus")))
    (let [[rc calls err] (lanes "jolt,,deps")]
      (is (= 2 rc))
      (is (empty? calls))
      (is (str/includes? err "bump: empty lane name in LANES"))
      (is (not (str/includes? err "bump: unknown lane "))))))

;;; ------------------------------------------------------------------ ripple

(defn- rpin [& {:as m}]
  (merge {:dep "io.github.jolt-lang/time" :path ["deps"] :tag "v0.0.20"
          :sha "e8" :ref nil :resolved "v0.0.20" :state "behind" :file "deps.edn"}
         m))

(defn- redge [to & [pins]]
  {:from "jolt-lang/time" :to to :latest {:tag "v0.0.21" :sha "ff"}
   :pins (or pins [(rpin)])})

(defn- rgraph [& edges]
  {:schema 1 :libraries [{:id "jolt-lang/time" :waves [(mapv :to edges)]}]
   :edges (vec edges) :ready (vec edges)})

(defn- ripple-fleet-file []
  (write! (tmp-dir) "fleet.json"
          (cheshire.core/generate-string
           {:projects []
            :bump   {"a" {:reviewers ["alice"]}}
            :ripple {"b" {:reviewers ["bob"]} "docs-engine" {:reviewers ["dee"]}}})))

(defn- ripple-run
  "Run ripple-main on old/new graphs (nil old means a missing file, :none no
  --old at all); {:rc :out :err :github-output :summary}."
  [old new & {:keys [all? env]}]
  (let [d  (tmp-dir)
        nf (write! d "new.json" (cheshire.core/generate-string new))
        of (cond (= :none old) nil
                 (nil? old) (str d "/missing.json")
                 :else (write! d "old.json" (cheshire.core/generate-string old)))
        go (str d "/out.txt")
        sm (str d "/summary.md")
        args (cond-> ["--new" nf] of (into ["--old" of]) all? (conj "--all"))
        r  (run #(cli/ripple-main args (merge {"FLEET_JSON" (ripple-fleet-file)
                                               "GITHUB_OUTPUT" go "GITHUB_STEP_SUMMARY" sm}
                                              env) {}))]
    (assoc r :github-output (when (fs/exists? go) (slurp go))
           :summary (when (fs/exists? sm) (slurp sm)))))

(deftest ripple-main-prints-changed-repos-test
  (let [old (rgraph (redge "jlt-commons/b"))
        new (rgraph (redge "jlt-commons/b") (redge "jlt-commons/docs-engine"))
        r   (ripple-run old new)
        out (cheshire.core/parse-string (str/trim (:out r)))]
    (is (= 0 (:rc r)))
    (is (= 1 (count (str/split-lines (str/trim (:out r))))))
    (is (= ["docs-engine"] (get out "repos")))
    (is (= ["b" "docs-engine"] (mapv #(get % "repo") (get out "runs"))))
    (is (= "deps" (get (first (get out "runs")) "lane")))
    (is (= [] (get out "skipped")))
    (is (= "repos=docs-engine\n" (:github-output r)))
    (is (str/includes? (:summary r) "docs-engine"))))

(deftest ripple-main-unchanged-test
  (let [g (rgraph (redge "jlt-commons/b"))
        r (ripple-run g g)]
    (is (= 0 (:rc r)))
    (is (= [] (get (cheshire.core/parse-string (str/trim (:out r))) "repos")))
    (is (= "repos=\n" (:github-output r)))))

(deftest ripple-main-missing-old-test
  (let [g (rgraph (redge "jlt-commons/b") (redge "jlt-commons/docs-engine"))]
    (doseq [old [nil :none]]
      (let [r (ripple-run old g)]
        (is (= 0 (:rc r)))
        (is (= ["b" "docs-engine"] (get (cheshire.core/parse-string (str/trim (:out r))) "repos")))
        (is (str/includes? (:err r) "ripple: no previous deps.json"))
        (is (str/includes? (:err r) "planning every repo"))))))

(deftest ripple-main-old-note-test
  (let [g (rgraph (redge "jlt-commons/b"))
        none (ripple-run :none g)
        miss (ripple-run nil g)
        d    (tmp-dir)
        bad  (write! d "old.json" "{not json")
        nf   (write! d "new.json" (cheshire.core/generate-string g))
        badr (run #(cli/ripple-main ["--new" nf "--old" bad] {"FLEET_JSON" (ripple-fleet-file)} {}))]
    (is (str/includes? (:err none) "ripple: no previous deps.json, planning every repo"))
    (is (not (str/includes? (:err none) "(")))
    (is (re-find #"ripple: no previous deps\.json \(.+\), planning every repo" (:err miss)))
    (is (re-find #"ripple: no previous deps\.json \(.+\), planning every repo" (:err badr)))
    (is (= 0 (:rc badr)))))

(deftest ripple-main-warns-on-bad-config-test
  (let [d  (tmp-dir)
        ff (write! d "fleet.json"
                   (cheshire.core/generate-string
                    {:projects [] :bump {}
                     :ripple {"b" {:reviewers ["bob"]} "broken" {}}}))
        nf (write! d "new.json" (cheshire.core/generate-string (rgraph (redge "jlt-commons/b"))))
        r  (run #(cli/ripple-main ["--new" nf "--all"] {"FLEET_JSON" ff} {}))]
    (is (= 0 (:rc r)))
    (is (str/includes? (:err r) "::warning::ripple broken: no reviewers in fleet.json ripple.<repo>"))
    (is (not (str/includes? (:err r) "::warning::ripple b:")))))

(deftest ripple-main-all-test
  (let [g (rgraph (redge "jlt-commons/b") (redge "jlt-commons/docs-engine"))
        r (ripple-run g g :all? true)]
    (is (= 0 (:rc r)))
    (is (= ["b" "docs-engine"] (get (cheshire.core/parse-string (str/trim (:out r))) "repos")))))

(deftest ripple-main-without-github-env-prints-only-json-test
  (let [d (tmp-dir)
        nf (write! d "new.json" (cheshire.core/generate-string (rgraph (redge "jlt-commons/b"))))
        r (run #(cli/ripple-main ["--new" nf "--all"] {"FLEET_JSON" (ripple-fleet-file)} {}))]
    (is (= 0 (:rc r)))
    (is (= 1 (count (str/split-lines (str/trim (:out r))))))))

(deftest ripple-main-bad-args-test
  (is (= 2 (:rc (run #(cli/ripple-main [] {"FLEET_JSON" (ripple-fleet-file)} {})))))
  (let [r (run #(cli/ripple-main ["--old" "x"] {"FLEET_JSON" (ripple-fleet-file)} {}))]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "ripple --new FILE [--old FILE] [--all]"))))

(deftest bump-repos-ripple-mode-test
  (let [r (run #(cli/bump-repos-main [] {"FLEET_JSON" (ripple-fleet-file) "REPOS" "" "RIPPLE" "true"} {}))]
    (is (= 0 (:rc r)))
    (is (= ["b" "docs-engine"] (cheshire.core/parse-string (str/trim (:out r))))))
  (let [r (run #(cli/bump-repos-main [] {"FLEET_JSON" (ripple-fleet-file) "REPOS" "" "RIPPLE" "yes"} {}))]
    (is (= ["a"] (cheshire.core/parse-string (str/trim (:out r)))))))

(deftest bump-repos-ripple-mode-drops-missing-names-test
  (let [env {"FLEET_JSON" (ripple-fleet-file) "REPOS" "b,gone,docs-engine" "RIPPLE" "true"}
        r (run #(cli/bump-repos-main [] env {}))]
    (is (= 0 (:rc r)))
    (is (= ["b" "docs-engine"] (cheshire.core/parse-string (str/trim (:out r)))))
    (is (str/includes? (:err r) "::warning::ripple: gone is no longer in the ripple block, skipped")))
  (let [r (run #(cli/bump-repos-main [] {"FLEET_JSON" (ripple-fleet-file) "REPOS" "gone" "RIPPLE" "true"} {}))]
    (is (= 0 (:rc r)))
    (is (= [] (cheshire.core/parse-string (str/trim (:out r)))))
    (is (str/includes? (:err r) "gone is no longer in the ripple block")))
  (let [r (run #(cli/bump-repos-main [] {"FLEET_JSON" (ripple-fleet-file) "REPOS" "b,gone"} {}))]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "unknown repos in request: b, gone"))))

(defn- ripple-bump-env [graph & {:as over}]
  (let [f (write! (tmp-dir) "deps.json" (cheshire.core/generate-string graph))]
    (bump-env "FLEET_JSON" (ripple-fleet-file) "RIPPLE" "true" "DEPS_JSON" f "DRY_RUN" "true" over)))

(deftest bump-main-ripple-runs-the-planned-lane-test
  (let [g (rgraph (redge "jlt-commons/b" [(rpin :tag nil :resolved "v0.1.0")]))
        r (run-bump ["b"] (ripple-bump-env g "LANES" "jolt,deps") {:repo "b" :outcome :dry-run})]
    (is (= 0 (:rc r)))
    (is (= 1 (count (:calls r))))
    (is (= [:pins] (mapv #(nth % 2) (:calls r))))
    (is (seq (:notes (:ctx r))))
    (is (= [] (:focus (:ctx r))))
    (is (contains? (:config (:ctx r)) "b"))))

(deftest bump-main-ripple-pins-stall-warns-test
  (let [g (rgraph (redge "jlt-commons/b" [(rpin :tag nil :resolved "v0.1.0")]))]
    (let [reason "bump PR #3 was closed without merging; delete antq/pins to re-enable"
          r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :skipped :reason reason})]
      (is (str/includes? (:err r) (str "::warning::ripple b: the pins lane can't proceed (" reason "), so its deps edges wait. Delete antq/pins to re-enable the lane, or add the :git/tag by hand."))))
    (testing "a missing ruleset points at the ruleset, not at antq/pins"
      (let [r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :skipped :reason bump/skip-no-rule})]
        (is (str/includes? (:err r) (str "::warning::ripple b: the pins lane can't proceed (" bump/skip-no-rule "), so its deps edges wait. Add the bump review ruleset to its default branch")))
        (is (not (str/includes? (:err r) "Delete antq/pins")))))
    (testing "any other reason gets the generic advice"
      (let [r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :skipped :reason "repo is archived"})]
        (is (str/includes? (:err r) "(repo is archived), so its deps edges wait. Fix the cause above, or add the :git/tag by hand."))
        (is (not (str/includes? (:err r) "Delete antq/pins")))))
    (let [r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :no-change :reason nil})]
      (is (str/includes? (:err r) "::warning::ripple b: the pins lane can't proceed (nothing to tag), so its deps edges wait. Add the :git/tag by hand.")))
    (let [r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :opened :reason nil})]
      (is (not (str/includes? (:err r) "pins lane can't proceed"))))
    (let [r (run-bump ["b"] (ripple-bump-env (rgraph (redge "jlt-commons/b")))
                      {:repo "b" :outcome :no-change :reason nil})]
      (is (not (str/includes? (:err r) "pins lane can't proceed"))))))

(deftest bump-main-ripple-passes-focus-test
  (let [g (rgraph (redge "jlt-commons/b"))
        r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :dry-run})]
    (is (= [:deps] (mapv #(nth % 2) (:calls r))))
    (is (= ["io.github.jolt-lang/time"] (:focus (:ctx r))))))

(deftest bump-main-ripple-nothing-ready-test
  (let [g (rgraph (redge "jlt-commons/docs-engine"))
        r (run-bump ["b"] (ripple-bump-env g) {:repo "b" :outcome :dry-run})]
    (is (= 0 (:rc r)))
    (is (empty? (:calls r)))
    (is (= "{\"repo\":\"b\",\"lane\":\"deps\",\"outcome\":\"no-change\",\"reason\":\"nothing ready for b\",\"pr-url\":null}"
           (str/trim (:out r))))))

(deftest bump-main-ripple-unknown-repo-test
  (let [r (run-bump ["a"] (ripple-bump-env (rgraph (redge "jlt-commons/b"))) {})]
    (is (= 2 (:rc r)))
    (is (empty? (:calls r)))))

(deftest bump-main-ripple-needs-deps-json-test
  (let [r (run-bump ["b"] (dissoc (ripple-bump-env (rgraph)) "DEPS_JSON") {})]
    (is (= 2 (:rc r)))
    (is (str/includes? (:err r) "DEPS_JSON"))
    (is (empty? (:calls r)))))
