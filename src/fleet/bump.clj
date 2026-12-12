(ns fleet.bump
  "The daily bump sweep. yeesun, a fork of antq that understands Jolt pins,
  runs over each opted-in Jolt project repository in two lanes, each with its
  own branch and pull request. The jolt lane (antq/jolt) moves only the Jolt
  pin; the deps lane (antq/bump) moves everything else and waits for a person
  to review it. The sweep itself never merges: fleet.automerge merges a clean
  jolt-lane PR once its checks pass, for repos opted in with automerge.

  This namespace holds the pure parts: reading the bump block of fleet.json,
  sorting an antq JSON report into what to bump, what to hold and what could
  not be resolved, and deciding whether the Jolt pin itself may move. The Jolt
  pin only moves to a version the canary has already passed for that
  repository."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [fleet.github :as github]))

;;; ------------------------------------------------------------- config

(defn- valid-reviewers? [reviewers]
  (and (vector? reviewers)
       (seq reviewers)
       (every? #(and (string? %) (not (str/blank? %))) reviewers)))

(defn reviewers-config
  "A reviewers block of a parsed fleet.json (bump or ripple) as {\"repo\"
  {:reviewers [..] :automerge bool}}. word names the block in the error
  message. :automerge is true only for a literal true. A repository without
  usable reviewers (missing, not a vector, empty, or with a blank or
  non-string entry) maps to {:error ..} and never to a default reviewer. An
  absent or nil block gives {}."
  [block word]
  (into {}
        (map (fn [[repo conf]]
               [(name repo)
                (if (valid-reviewers? (:reviewers conf))
                  {:reviewers (:reviewers conf) :automerge (true? (:automerge conf))}
                  {:error (str "no reviewers in fleet.json " word ".<repo>")})]))
        block))

(defn bump-config
  "The bump block of a parsed fleet.json, see reviewers-config."
  [fleet]
  (reviewers-config (:bump fleet) "bump"))

(defn select-repos
  "The repositories to sweep. A nil or blank request means every configured
  repository, sorted. Otherwise the request is split on commas and whitespace
  and keeps its own order, first appearance winning over repeats. Names missing from config throw ex-info with
  :unknown."
  [config requested]
  (if (or (nil? requested) (str/blank? requested))
    (vec (sort (keys config)))
    (let [wanted  (vec (distinct (remove str/blank? (str/split requested #"[,\s]+"))))
          unknown (vec (remove #(contains? config %) wanted))]
      (when (seq unknown)
        (throw (ex-info (str "unknown repos in request: " (str/join ", " unknown))
                        {:unknown unknown})))
      wanted)))

;;; ------------------------------------------------------ classification

(defn jolt-upgradable?
  "True for a report entry the Jolt-aware upgrader rewrites: the Jolt pin in a
  workflow (setup-jolt input or a jolt-env-pin variable), or a git tag and sha
  dependency in a deps file. Mirrors antq.upgrade/jolt-upgradable?."
  [entry]
  (boolean
   (or (and (= "jolt-lang/jolt" (:name entry))
            (= "github-action" (:project entry))
            (contains? #{"jolt-env-pin" "jlt-commons/setup-jolt"}
                       (get-in entry [:extra :type])))
       (and (= "clojure" (:project entry))
            (= "git-tag-and-sha" (:type entry))))))

(defn classify
  "Split a report into {:bump :held :unresolved}, each in report order.
  A nil latest-version is unresolved, a Jolt-upgradable entry is bumped, and
  everything else is held back."
  [report]
  (reduce (fn [acc entry]
            (update acc
                    (cond (nil? (:latest-version entry)) :unresolved
                          (jolt-upgradable? entry)       :bump
                          :else                          :held)
                    conj entry))
          {:bump [] :held [] :unresolved []}
          report))

;;; ------------------------------------------------------------ Jolt pin

(defn- strip-v [version] (str/replace (str version) #"^v" ""))

(defn- version-parts [version]
  (mapv #(or (parse-long %) 0) (str/split (strip-v version) #"\.")))

(defn- compare-versions
  "Element-wise numeric comparison, the shorter version padded with zeros, so
  1.0 is higher than 0.9.9 (vector compare would order by length first)."
  [a b]
  (let [pa (version-parts a)
        pb (version-parts b)
        n  (max (count pa) (count pb))
        pad (fn [p] (into p (repeat (- n (count p)) 0)))]
    (compare (pad pa) (pad pb))))

(defn jolt-target
  "The highest Jolt version, without a leading v, among the bumped
  jolt-lang/jolt entries. Nil when there are none."
  [classified]
  (some->> (:bump classified)
           (filter #(= "jolt-lang/jolt" (:name %)))
           (map #(strip-v (:latest-version %)))
           seq
           (reduce #(if (neg? (compare-versions %1 %2)) %2 %1))))

(defn pin-decision
  "Whether the Jolt pin of repo may move to target. It may when the canary's
  latest cell for that repository passed on exactly that version. Otherwise
  :reason says why not, and is nil when there is no target to move to."
  [status repo target]
  (if (nil? target)
    {:bump? false :reason nil}
    (if-let [project (first (filter #(= repo (:name %)) (:projects status)))]
      (let [cell   (get-in project [:cells :latest])
            same?  (= target (:version cell))
            result (when same? (:result cell))]
        (if (= "pass" result)
          {:bump? true :reason nil}
          {:bump? false
           :reason (str "canary at jolt " target ": " (or result "no result yet"))}))
      {:bump? false :reason "not in the canary fleet, so the Jolt pin stays"})))

(defn passed-on
  "The sorted names of the projects whose canary latest cell passed on exactly
  version (a leading v is ignored). These are the repos pin-decision would let
  move to it, so the canary starts the sweep early when this is non-empty."
  [status version]
  (let [v (some-> version strip-v not-empty)]
    (->> (:projects status)
         (filter #(let [cell (get-in % [:cells :latest])]
                    (and v (= v (:version cell)) (= "pass" (:result cell)))))
         (map :name)
         sort
         vec)))

;;; ------------------------------------------------- review rule, branch

(defn review-rule-ok?
  "True when the branch rules (the body of GET repos/{o}/{r}/rules/branches/
  {branch}) hold a pull_request rule that needs at least one approval and
  either dismisses stale reviews on push or wants approval of the last push.
  Classic branch protection isn't visible there and doesn't count."
  [rules]
  (boolean
   (some (fn [{:keys [type parameters]}]
           (and (= "pull_request" type)
                (>= (or (:required_approving_review_count parameters) 0) 1)
                (or (true? (:dismiss_stale_reviews_on_push parameters))
                    (true? (:require_last_push_approval parameters)))))
         rules)))

(defn branch-action
  "What the sweep does with its branch (default antq/bump): :create, :refresh
  (with the open PR's number) or :skip (with a reason). A branch whose latest
  PR was closed unmerged, or that carries a commit from anyone but the bot, is
  left alone."
  [{:keys [branch-exists? latest-pr commit-logins bot-login branch]
    :or {branch "antq/bump"}}]
  (let [closed-unmerged? (and latest-pr
                              (= "closed" (:state latest-pr))
                              (nil? (:merged_at latest-pr)))]
    (cond
      (and branch-exists? closed-unmerged?)
      {:action :skip :pr-number (:number latest-pr)
       :reason (str "bump PR #" (:number latest-pr)
                    " was closed without merging; delete " branch " to re-enable")}

      (and branch-exists? (some #(not= bot-login %) commit-logins))
      {:action :skip :pr-number nil
       :reason (str branch " has commits from someone other than the bot")}

      (and latest-pr (= "open" (:state latest-pr)))
      {:action :refresh :pr-number (:number latest-pr) :reason nil}

      :else
      {:action :create :pr-number nil :reason nil})))

;;; ------------------------------------------------------------- PR text

(def pr-title "Bump Jolt deps")

(def pins-title "Pin git deps by tag")

(defn jolt-pr-title [target] (str "Bump Jolt to " target))

(def automerge-marker
  "The line a jolt-lane PR body carries when fleet.automerge may merge it."
  "<!-- fleet:automerge -->")

(def ^:private opening
  "Opened by the ci-builds bump sweep. It never merges. If you push to antq/bump (including Update branch), the sweep stops refreshing it. If you close this PR without merging, the sweep leaves this repo alone until the branch is deleted.")

(def ^:private closing
  "Green CI here means this project's checks passed on these versions. It doesn't mean the bump is safe to merge. The reviewer decides.")

(def ^:private jolt-opening
  "Opened by the ci-builds bump sweep. It moves only the Jolt pin; other dependency bumps come in their own PR from antq/bump. If you push to antq/jolt (including Update branch), the sweep stops refreshing it. If you close this PR without merging, the sweep leaves antq/jolt alone until the branch is deleted.")

(def ^:private jolt-auto-closing
  "ci-builds merges this PR by itself (fleet:automerge) once every workflow run on it has passed, after checking again that the diff changes nothing but Jolt version numbers in workflow files.")

(def ^:private jolt-no-auto
  "This PR won't merge by itself: some Jolt pins couldn't be rewritten. A person reviews and merges it.")

(defn- github-repo-url
  "https://github.com/o/r for a GitHub remote URL (https or git@ form, with or
  without .git), else nil."
  [url]
  (when (string? url)
    (let [u (-> url
                (str/replace #"^git@github\.com:" "https://github.com/")
                (str/replace #"/+$" "")
                (str/replace #"\.git$" ""))]
      (when (re-find #"^https://github\.com/[^/]+/[^/]+$" u) u))))

(defn- changes-cell [{:keys [name version latest-version changes-url extra]}]
  (cond
    (not (str/blank? changes-url)) changes-url
    :else
    (if-let [repo (github-repo-url (:url extra))]
      (let [fix (if (= "jolt-lang/jolt" name) #(str "v" (strip-v %)) str)]
        (str repo "/compare/" (fix version) "..." (fix latest-version)))
      "-")))

(defn- to-cell
  "The target version as it will appear in the file: a leading v is dropped
  when the current version has none."
  [{:keys [version latest-version]}]
  (if (str/starts-with? (str version) "v") latest-version (strip-v latest-version)))

(defn- file-cell [e] (or (not-empty (:file e)) "-"))

(defn- bumped-table [bumped]
  (str "| dep | file | from | to | changes |\n| --- | --- | --- | --- | --- |\n"
       (str/join "\n"
                 (map (fn [e]
                        (str "| " (:name e) " | " (file-cell e) " | " (:version e) " | " (to-cell e)
                             " | " (changes-cell e) " |"))
                      bumped))))

(defn- not-rewritten-bullet [e]
  (str "- " (:name e) " in " (file-cell e) ": " (:version e) " \u2192 " (to-cell e)))

(defn- stuck-reason
  "The :skipped reason when antq found bumps but rewrote none of them."
  [not-rewritten]
  (str "antq couldn't rewrite any pin, update by hand: "
       (str/join "; " (map #(subs (not-rewritten-bullet %) 2) not-rewritten))))

(defn- not-bumped-bullet [{:keys [name version latest-version type]}]
  (if (= "git-sha" type)
    (str "- " name ": newer commits exist (pinned by sha, so the sweep leaves it)")
    (str "- " name ": " version " → " latest-version " (" type ", held back in Jolt mode)")))

(defn- ripple-section
  "The `### Ripple` section for a run's notes, or nil without any."
  [notes]
  (when (seq notes)
    (str "### Ripple\n\n"
         (str/join "\n"
                   (map (fn [{:keys [from tag wave waves]}]
                          (str "- " from " " tag " is ready: everything it pins is current."
                               (when wave
                                 (str " This repo is in wave " wave " of " waves " after it."))))
                        notes)))))

(defn- not-ready-section
  "The `### Not in this ripple run` section for bump entries a focus left out, or nil."
  [not-ready]
  (when (seq not-ready)
    (str "### Not in this ripple run\n\n"
         (str/join "\n" (map (fn [{:keys [name version latest-version]}]
                                (str "- " name ": " version " → " latest-version))
                              not-ready)))))

(defn pr-body
  "The pull request body, markdown. bumped, held, unresolved and not-rewritten
  are classified report entries (the caller drops jolt-lang/jolt from bumped
  when the pin is held, and bumped holds only entries verified as rewritten),
  pin is the pin-decision, target the Jolt version in play and jolt-partial?
  says some Jolt pins couldn't be rewritten. The optional notes add a Ripple
  section after the table, and not-ready (entries a focus left out) a Not in
  this ripple run section before Not bumped."
  [{:keys [bumped held unresolved not-rewritten jolt-partial? pin target notes not-ready]}]
  (let [held (filter #(not= (:version %) (:latest-version %)) held)]
    (str/join
     "\n\n"
     (cond-> [opening
              (str "### Bumped\n\n" (bumped-table bumped))]
       (seq notes)
       (conj (ripple-section notes))
       (seq not-rewritten)
       (conj (str "### Not rewritten (update by hand)\n\n"
                  (str/join "\n" (map not-rewritten-bullet not-rewritten))))
       target
       (conj (str "### Jolt\n\n"
                  (if (:bump? pin)
                    (if jolt-partial?
                      "Jolt pin partly moved: some pins couldn't be rewritten (see Not rewritten)."
                      (str "Jolt pin moved to " target
                           "; the fleet canary passed at that version (https://jlt-commons.github.io/fleet/)."))
                    (str "Jolt pin not moved: " (:reason pin) "."))))
       (seq not-ready)
       (conj (not-ready-section not-ready))
       (seq held)
       (conj (str "### Not bumped\n\n" (str/join "\n" (map not-bumped-bullet held))))
       (seq unresolved)
       (conj (str "### Couldn't check\n\n"
                  (str/join "\n" (map #(str "- " (:name %)) unresolved))))
       true
       (conj closing)))))

(defn jolt-pr-body
  "The jolt lane's PR body, markdown. bumped holds the rewritten
  jolt-lang/jolt entries, not-rewritten those antq left, jolt-partial? says
  some pins stayed behind, target is the Jolt version and automerge? whether
  the repo opted in. Only a clean rewrite in an opted-in repo carries the
  automerge-marker."
  [{:keys [bumped not-rewritten jolt-partial? target automerge?]}]
  (let [clean? (and (seq bumped) (empty? not-rewritten) (not jolt-partial?))]
    (str/join
     "\n\n"
     (cond-> [jolt-opening
              (str "### Bumped\n\n" (bumped-table bumped))]
       (seq not-rewritten)
       (conj (str "### Not rewritten (update by hand)\n\n"
                  (str/join "\n" (map not-rewritten-bullet not-rewritten))))
       true
       (conj (str "### Jolt\n\n"
                  (if jolt-partial?
                    "Jolt pin partly moved: some pins couldn't be rewritten (see Not rewritten)."
                    (str "Jolt pin moved to " target
                         "; the fleet canary passed at that version (https://jlt-commons.github.io/fleet/)."))))
       true
       (conj (cond (and automerge? clean?) (str jolt-auto-closing "\n\n" automerge-marker)
                   automerge?              jolt-no-auto
                   :else                   closing))))))

(def ^:private pins-opening
  "Opened by the ci-builds bump sweep (pins lane). It adds :git/tag to git deps pinned by sha alone. Every sha stays exactly as it was, so no dependency moves.")

(def ^:private pins-closing
  "The sweep never merges this PR. If you push to antq/pins (including Update branch), the sweep stops refreshing it. If you close this PR without merging, the sweep leaves this repo's pins lane alone until the branch is deleted. Green CI here means this project's checks passed. The reviewer decides.")

(defn pins-pr-body
  "The pins lane's PR body, markdown. tagged holds the yeesun entries that got
  a :git/tag ({:name :file :sha :tag}), left the entries it couldn't tag
  ({:name :file :sha :result}). Optional notes add a Ripple section after the
  table. It never carries the automerge marker."
  [{:keys [tagged left notes]}]
  (str/join
   "\n\n"
   (cond-> [pins-opening
            (str "| dep | file | sha | tag |\n| --- | --- | --- | --- |\n"
                 (str/join "\n"
                           (map (fn [e] (str "| " (:name e) " | " (file-cell e) " | " (:sha e)
                                             " | " (:tag e) " |"))
                                tagged)))]
     (seq notes)
     (conj (ripple-section notes))
     (seq left)
     (conj (str "### Left as sha only\n\n"
                (str/join "\n"
                          (map (fn [e] (str "- " (:name e) " in " (file-cell e) ": "
                                            (if (= "no-tag" (:result e))
                                              "no tag points at this commit"
                                              "the repository's tags couldn't be read")))
                               left))))
     true
     (conj pins-closing))))

;;; ------------------------------------------------- verify the rewrite

(defn- entry-key [e] [(:name e) (:file e) (:version e)])

(defn verify-bumps
  "Check the pre-upgrade bump entries against the report taken after the
  upgrade. An entry whose [name file version] is still in the second report
  was not rewritten. Returns {:bumped :not-rewritten :jolt-partial?}.
  jolt-partial? is true when the Jolt pin was meant to move to target (pin
  is the pin-decision) and the second report still lists a jolt-lang/jolt
  entry at some other version."
  [pre after pin target]
  (let [left (set (map entry-key after))]
    {:bumped        (vec (remove #(contains? left (entry-key %)) pre))
     :not-rewritten (vec (filter #(contains? left (entry-key %)) pre))
     :jolt-partial? (boolean
                     (and (:bump? pin) target
                          (some #(and (= "jolt-lang/jolt" (:name %))
                                      (not= target (strip-v (:version %))))
                                after)))}))

;;; ---------------------------------------------------------- bump-repo!

(defn sh
  "Run a command in dir (nil for the current directory) with env as the whole
  child environment. Returns {:exit :out :err}; never throws on a non-zero
  exit."
  [dir env & args]
  (let [{:keys [exit out err]} (apply p/sh {:dir dir :env env} args)]
    {:exit exit :out out :err err}))

(def ^:private skip-no-rule
  "default branch has no ruleset requiring an approving review that is re-required on push")

(defn- finish!
  "End bump-repo! early with result (bump-repo! adds the repo)."
  [result]
  (throw (ex-info "bump-repo! finished" {::result result})))

(defn- step
  "Run f. Any exception other than finish! becomes a :failed result naming
  the step."
  [what f]
  (try
    (f)
    (catch Exception e
      (if (::result (ex-data e))
        (throw e)
        (finish! {:outcome :failed
                  :reason (str what " failed: " (or (ex-message e) (str e)))})))))

(defn- tail-lines [s n]
  (str/join "\n" (take-last n (str/split-lines (str/trim (str s))))))

(defn- run-antq!
  "Run antq via ctx's :sh in dir. Exit 0 and 1 are fine (1 means there were
  outdated deps); anything else fails the step."
  [{:keys [sh antq-cmd read-env]} dir extra-args]
  (let [{:keys [exit err] :as r} (apply sh dir read-env (concat antq-cmd extra-args))]
    (when-not (contains? #{0 1} exit)
      (throw (ex-info (str "exit " exit ": " (tail-lines err 5)) {})))
    r))

(defn- parse-report
  "The JSON array on the last stdout line of an antq run, else throws naming
  the exit code and the last stderr lines. A crashed antq can exit 1 too, so
  the exit code alone doesn't prove the run worked."
  [{:keys [exit out err]}]
  (let [bad  #(ex-info (str "stdout does not end with a JSON array (exit " exit "): "
                            (tail-lines err 5)) {})
        line (last (str/split-lines (str/trim (str out))))]
    (when-not (str/starts-with? (str line) "[") (throw (bad)))
    (let [report (try (json/parse-string line true) (catch Exception _ nil))]
      (when-not (sequential? report) (throw (bad)))
      report)))

(defn- check-branch
  "The branch-action for branch plus :head-sha, the branch's current head
  (nil when absent). A 404 from the ref call means the branch is absent. Any
  other error propagates, because branch-action reads an empty commit list as
  no foreign commits. A branch that exists but can't be compared with the
  default branch (404 from the compare call) ends the run as :failed."
  [{:keys [gh owner bot]} repo default branch]
  (let [base      (str "repos/" owner "/" repo)
        ref       (try {:found ((:get-json gh) (str base "/git/ref/heads/" branch))}
                       (catch Exception e
                         (if (= 404 (github/status-of e)) {:found nil} (throw e))))
        latest-pr (first ((:get-json gh) (str base "/pulls?head=" owner ":" branch "&state=all")))
        compared  (try {:found ((:get-json gh) (str base "/compare/" default "..." branch))}
                       (catch Exception e
                         (if (= 404 (github/status-of e)) {:found nil} (throw e))))
        exists?   (some? (:found ref))]
    (when (and exists? (nil? (:found compared)))
      (finish! {:outcome :failed
                :reason (str branch " exists but GitHub can't compare it with "
                             default "; check it by hand")}))
    (assoc (branch-action {:branch-exists? exists?
                           :latest-pr      latest-pr
                           :commit-logins  (mapv #(get-in % [:author :login]) (:commits (:found compared)))
                           :bot-login      (:login bot)
                           :branch         branch})
           :head-sha (get-in ref [:found :object :sha]))))

(defn- request-reviewers!
  "Request the configured reviewers on PR number. Nil on success, else the
  failure message. GitHub refuses the whole request with a 422 when any one
  reviewer can't be asked (read-only access, say), so on a failure each
  reviewer is asked alone and the message names only those still refused."
  [{:keys [gh owner config]} repo number]
  (let [path      (str "repos/" owner "/" repo "/pulls/" number "/requested_reviewers")
        reviewers (:reviewers (get config repo))
        ask       (fn [rs]
                    (try ((:post-json gh) path {:reviewers rs}) nil
                         (catch Exception e (or (ex-message e) (str e)))))]
    (when (ask reviewers)
      (some->> reviewers
               (keep (fn [r] (when-let [err (ask [r])] (str r ": " err))))
               seq
               (str/join "; ")))))

(defn- open-pr!
  "Create the PR and request reviewers. A reviewer failure after the PR exists
  still reports :opened, so the PR isn't lost behind a failure. A failure
  between the push and this call leaves the branch pushed with only bot
  commits and no open PR, and the next run takes :create and recovers."
  [{:keys [gh owner] :as ctx} repo default branch title body]
  (let [pr  ((:post-json gh) (str "repos/" owner "/" repo "/pulls")
                             {:title title :head branch :base default :body body})
        err (request-reviewers! ctx repo (:number pr))]
    {:outcome :opened
     :reason  (when err (str "PR opened but requesting reviewers failed: " err))
     :pr-url  (:html_url pr)}))

(def lane-branch
  "The branch each lane pushes and opens its PR from."
  {:jolt "antq/jolt" :deps "antq/bump" :pins "antq/pins"})

(defn- jolt-entry? [e] (= "jolt-lang/jolt" (:name e)))

(defn- prepare!
  "Config, archived check, branch rules, branch check and clone. Returns
  {:conf :base :default :act :dir}, or finishes the run early."
  [{:keys [gh sh owner config write-env work-dir] :as ctx} repo lane]
  (let [branch (lane-branch lane)
        conf (get config repo)
        _    (when (:error conf) (finish! {:outcome :skipped :reason (:error conf)}))
        base (str "repos/" owner "/" repo)
        info (step "reading the repository" #((:get-json gh) base))
        _    (when (true? (:archived info))
               (finish! {:outcome :skipped :reason "repo is archived"}))
        default (:default_branch info)
        rules (step "reading the branch rules"
                    #((:get-json gh) (str base "/rules/branches/" default)))
        _    (when-not (review-rule-ok? rules)
               (finish! {:outcome :skipped :reason skip-no-rule}))
        act  (step (str "checking " branch) #(check-branch ctx repo default branch))
        _    (when (= :skip (:action act))
               (finish! {:outcome :skipped :reason (:reason act)}))
        dir  (str work-dir "/" repo "-" (name lane))
        _    (step "git clone"
                   #(let [{:keys [exit err]}
                          (sh nil write-env "git" "clone" "--depth" "1" "--branch" default
                              (str "https://github.com/" owner "/" repo) dir)]
                      (when-not (zero? exit)
                        (throw (ex-info (str "exit " exit ": " (tail-lines err 5)) {})))))]
    {:conf conf :base base :default default :act act :dir dir}))

(defn- dirty?
  "True when dir has tracked-file changes, matching what `commit -am` commits:
  the Clojure CLI leaves an untracked .cpcache/ in the clone."
  [{:keys [sh]} dir]
  (step "git status"
        #(let [{:keys [exit out err]} (sh dir {} "git" "status" "--porcelain"
                                          "--untracked-files=no")]
           (when-not (zero? exit)
             (throw (ex-info (str "exit " exit ": " (tail-lines err 5)) {})))
           (not (str/blank? out)))))

(defn- antq-change!
  "The jolt and deps lanes' middle: report, upgrade, re-check, verify. Returns
  {:title :body}, or finishes the run early."
  [{:keys [status focus notes] :as ctx} repo lane {:keys [conf dir]}]
  (let [focus (when (and (= :deps lane) (seq focus)) (vec focus))
        report-args ["--jolt" "--reporter=json"]
        classified (step "antq report"
                         #(classify (parse-report (run-antq! ctx dir report-args))))
        target (jolt-target classified)
        pin    (pin-decision status repo target)
        _    (when (and (= :jolt lane) (not (:bump? pin)))
               (finish! {:outcome :no-change
                         :reason (when (:reason pin) (str "Jolt pin stays: " (:reason pin)))}))
        pre    (if (= :jolt lane)
                 (filterv jolt-entry? (:bump classified))
                 (vec (remove jolt-entry? (:bump classified))))
        not-ready (if focus (vec (remove #(contains? (set focus) (:name %)) pre)) [])
        pre    (if focus (vec (filter #(contains? (set focus) (:name %)) pre)) pre)
        _    (when (and focus (empty? pre))
               (finish! {:outcome :no-change
                         :reason (str "nothing to bump for focus " (str/join ", " focus))}))
        _    (step "antq upgrade"
                   #(parse-report
                     (run-antq! ctx dir
                                (into ["--jolt" "--upgrade" "--force" "--reporter=json"]
                                      (cond (= :jolt lane) ["--focus=jolt-lang/jolt"]
                                            focus          (map (fn [n] (str "--focus=" n)) focus)
                                            :else          ["--exclude=jolt-lang/jolt"])))))
        after (step "antq re-check"
                    #(parse-report (run-antq! ctx dir report-args)))
        {:keys [bumped not-rewritten jolt-partial?]}
        (verify-bumps pre after (if (= :jolt lane) pin {:bump? false}) target)
        _    (when-not (dirty? ctx dir)
               (finish! (if (seq not-rewritten)
                          {:outcome :skipped :reason (stuck-reason not-rewritten)}
                          {:outcome :no-change :reason nil})))
        _    (when (empty? bumped)
               (finish! {:outcome :failed
                         :reason "antq changed files but the report lists nothing to bump"}))]
    {:title (if (= :jolt lane) (jolt-pr-title target) pr-title)
     :body  (if (= :jolt lane)
              (jolt-pr-body {:bumped bumped :not-rewritten not-rewritten
                             :jolt-partial? jolt-partial? :target target
                             :automerge? (:automerge conf)})
              (pr-body {:bumped bumped :held (:held classified)
                        :unresolved (:unresolved classified) :not-rewritten not-rewritten
                        :jolt-partial? false :pin nil :target nil
                        :notes notes :not-ready not-ready}))}))

(defn- pins-change!
  "The pins lane's middle: tag bare-sha pins with yeesun, then check that no
  taggable pin is left and that no tagged pin shows up again. Returns
  {:title :body}, or finishes the run early."
  [{:keys [notes] :as ctx} _repo _lane {:keys [dir]}]
  (let [run   (fn [what args] (step what #(parse-report (run-antq! ctx dir args))))
        first-run (run "yeesun tag-bare-shas" ["--tag-bare-shas" "--upgrade"])
        tagged (filterv #(= "tagged" (:result %)) first-run)
        left   (filterv #(contains? #{"no-tag" "tags-unreadable"} (:result %)) first-run)
        check  (run "yeesun tag-bare-shas re-check" ["--tag-bare-shas"])
        pin-key (fn [e] [(:name e) (:file e) (:sha e)])
        written (set (map pin-key tagged))
        stuck  (filterv #(or (= "taggable" (:result %)) (contains? written (pin-key %))) check)
        unreadable (filterv #(= "tags-unreadable" (:result %)) first-run)
        _    (when (seq stuck)
               (finish! {:outcome :skipped
                         :reason (str/join "; " (map #(str "tag not written: " (:name %) " in " (:file %))
                                                     stuck))}))
        dirty (dirty? ctx dir)
        _    (when (and (not dirty) (empty? tagged) (seq unreadable))
               (finish! {:outcome :skipped
                         :reason (str "could not read tags: "
                                     (str/join "; " (map #(str (:name %) " in " (:file %))
                                                         unreadable)))}))
        _    (when (and (not dirty) (empty? tagged))
               (finish! {:outcome :no-change :reason nil}))
        _    (when (empty? tagged)
               (finish! {:outcome :failed
                         :reason "yeesun changed files but reported nothing tagged"}))
        _    (when (not dirty)
               (finish! {:outcome :failed
                         :reason "yeesun reported tags but changed no files"}))]
    {:title pins-title
     :body  (pins-pr-body {:tagged tagged :left left :notes notes})}))

(defn- publish!
  "Commit, print on a dry run, push, and open or refresh the lane's PR."
  [{:keys [gh sh bot write-env dry-run?] :as ctx} repo lane
   {:keys [base default act dir]} {:keys [title body]}]
  (let [branch (lane-branch lane)
        {:keys [login id]} bot]
    (step "git commit"
          #(let [{:keys [exit err]}
                 (sh dir {} "git" "-c" (str "user.name=" login)
                     "-c" (str "user.email=" id "+" login "@users.noreply.github.com")
                     "commit" "-am" title)]
             (when-not (zero? exit)
               (throw (ex-info (str "exit " exit ": " (tail-lines err 5)) {})))))
    (when dry-run?
      (println (:out (sh dir {} "git" "show" "--stat" "HEAD")))
      (println (:out (sh dir {} "git" "show" "--format=" "HEAD")))
      (println body)
      (finish! {:outcome :dry-run :reason nil}))
    (step "git push"
          #(let [{:keys [exit err]}
                 (sh dir write-env "git" "push"
                     (str "--force-with-lease=refs/heads/" branch ":" (:head-sha act))
                     "origin" (str "HEAD:refs/heads/" branch))]
             (when-not (zero? exit)
               (throw (ex-info (str "exit " exit ": " (tail-lines err 5)) {})))))
    (if (= :create (:action act))
      (step "opening the pull request" #(open-pr! ctx repo default branch title body))
      (step "refreshing the pull request"
            #(let [pr  ((:patch-json gh) (str base "/pulls/" (:pr-number act))
                                         {:title title :body body})
                   ;; The ruleset dismisses approvals on push, so ask again.
                   err (request-reviewers! ctx repo (:number pr))]
               {:outcome :refreshed
                :reason  (when err (str "PR refreshed but requesting reviewers failed: " err))
                :pr-url  (:html_url pr)})))))

(defn- bump! [ctx repo lane]
  (let [prep   (prepare! ctx repo lane)
        change ((if (= :pins lane) pins-change! antq-change!) ctx repo lane prep)]
    (publish! ctx repo lane prep change)))

(def ^:private secret-env
  "Parent environment variables no child process may inherit."
  ["GH_TOKEN" "WRITE_AUTH" "READ_AUTH"])

(defn bump-repo!
  "Run one repository through one lane of the bump sweep (lane :jolt, :deps
  or :pins, default :deps): check the review rule and the lane's branch, clone,
  run antq, push the branch and open or refresh the PR. The jolt lane moves
  only the Jolt pin, and only when the canary passed the target for this
  repo; the deps lane moves everything but the Jolt pin. Returns {:repo :lane
  :outcome :reason :pr-url}, outcome one of :skipped :no-change :dry-run
  :opened :refreshed :failed. It never throws and never merges.

  ctx: :gh (client with the repo-scoped write token), :sh (fn of dir env & args,
  default sh), :owner, :config, :status, :bot {:login :id}, :antq-cmd,
  :write-env, :read-env, :work-dir, :dry-run?, :base-env (the parent
  environment, default the real one). Every child process gets :base-env
  minus GH_TOKEN, WRITE_AUTH and READ_AUTH, with the step's own env merged in,
  so code in the cloned repo never sees a credential it wasn't handed."
  ([ctx repo] (bump-repo! ctx repo :deps))
  ([ctx repo lane]
   (let [raw  (or (:sh ctx) sh)
         base (apply dissoc (or (:base-env ctx) (into {} (System/getenv))) secret-env)
         ctx  (assoc ctx :sh (fn [dir env & args] (apply raw dir (merge base env) args)))
         res (try
               (bump! ctx repo lane)
               (catch Throwable e
                 (or (::result (ex-data e))
                     {:outcome :failed :reason (str "unexpected: " (or (ex-message e) (str e)))})))]
     (into {:repo repo :lane lane :reason nil :pr-url nil} res))))
