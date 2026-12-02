(ns fleet.bump-test
  "The bump sweep's pure parts: config, report classification and the Jolt
  pin decision. The report fixture is the antq fork's recording."
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is]]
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

(deftest review-rule-ok?-test
  (let [pr (fn [params] [{:type "pull_request" :parameters params}])]
    (are [rules ok] (= ok (bump/review-rule-ok? rules))
      []                                                                       false
      (pr {:required_approving_review_count 1 :dismiss_stale_reviews_on_push true}) true
      (pr {:required_approving_review_count 1 :require_last_push_approval true})    true
      (pr {:required_approving_review_count 1 :dismiss_stale_reviews_on_push false
           :require_last_push_approval false})                                 false
      (pr {:required_approving_review_count 0 :dismiss_stale_reviews_on_push true}) false
      [{:type "deletion"}]                                                     false)))

(deftest branch-action-test
  (let [bot "ci-bot"
        in  (fn [m] (merge {:branch-exists? true :latest-pr nil :commit-logins [bot] :bot-login bot} m))]
    (is (= {:action :skip :pr-number 7
            :reason "bump PR #7 was closed without merging; delete antq/bump to re-enable"}
           (bump/branch-action (in {:latest-pr {:number 7 :state "closed" :merged_at nil}}))))
    (is (= {:action :skip :pr-number nil
            :reason "antq/bump has commits from someone other than the bot"}
           (bump/branch-action (in {:commit-logins [bot "alice"]}))))
    (is (= :skip (:action (bump/branch-action (in {:commit-logins [bot nil]})))))
    (is (= {:action :refresh :pr-number 9 :reason nil}
           (bump/branch-action (in {:latest-pr {:number 9 :state "open" :merged_at nil}}))))
    (is (= :create (:action (bump/branch-action (in {:branch-exists? false})))))
    (is (= :create (:action (bump/branch-action
                             (in {:latest-pr {:number 5 :state "closed" :merged_at "2026-12-01T00:00:00Z"}})))))
    (is (= :create (:action (bump/branch-action
                             (in {:branch-exists? false
                                  :latest-pr {:number 5 :state "closed" :merged_at nil}})))))))

(deftest pr-title-test
  (is (= "Bump Jolt deps" bump/pr-title)))

(def ^:private opening
  "Opened by the ci-builds bump sweep. It never merges. If you push to antq/bump, the sweep stops refreshing it. If you close this PR without merging, the sweep leaves this repo alone until the branch is deleted.")
(def ^:private closing
  "Green CI here means this project's checks passed on these versions. It doesn't mean the bump is safe to merge. The reviewer decides.")

(defn- body [pin]
  (let [c (bump/classify (report))]
    (bump/pr-body {:bumped (:bump c) :held (:held c) :unresolved (:unresolved c)
                   :pin pin :target (bump/jolt-target c)})))

(deftest pr-body-test
  (let [b (body {:bump? true :reason nil})]
    (is (str/starts-with? b opening))
    (is (str/ends-with? (str/trim b) closing))
    (is (str/includes? b "| dep | from | to | changes |"))
    (is (str/includes? b "| jolt-lang/nrepl | v0.4.5 | v0.4.6 | https://github.com/jolt-lang/nrepl/compare/v0.4.5...v0.4.6 |"))
    (is (str/includes? b "Jolt pin moved to 0.8.32; the fleet canary passed at that version (https://jlt-commons.github.io/fleet/)."))
    (is (str/includes? b "- net.b12n/phikun: newer commits exist (pinned by sha, so the sweep leaves it)"))
    (is (str/includes? b "- selmer/selmer: 1.12.50 \u2192 1.13.5 (java, held back in Jolt mode)"))
    (is (str/includes? b "### Couldn't check\n\n- no-such/lib"))
    (is (< (str/index-of b "### Bumped") (str/index-of b "### Jolt")
           (str/index-of b "### Not bumped") (str/index-of b "### Couldn't check"))))
  (is (str/includes? (body {:bump? false :reason "not in the canary fleet, so the Jolt pin stays"})
                     "Jolt pin not moved: not in the canary fleet, so the Jolt pin stays."))
  (let [b (bump/pr-body {:bumped [] :held [] :unresolved [] :pin {:bump? false :reason nil} :target nil})]
    (is (not (str/includes? b "### Jolt")))
    (is (not (str/includes? b "### Not bumped")))
    (is (not (str/includes? b "### Couldn't check"))))
  (let [e (fn [url] {:name "x/y" :version "v1" :latest-version "v2" :extra {:url url}})
        row (fn [url] (bump/pr-body {:bumped [(e url)] :held [] :unresolved [] :pin nil :target nil}))]
    (is (str/includes? (row "git@github.com:o/r.git") "https://github.com/o/r/compare/v1...v2"))
    (is (str/includes? (row "https://github.com/o/r.git") "https://github.com/o/r/compare/v1...v2"))
    (is (str/includes? (row "https://gitlab.com/o/r") "| x/y | v1 | v2 | - |"))))
