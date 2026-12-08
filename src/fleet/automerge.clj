(ns fleet.automerge
  "Merge the bump sweep's jolt-lane pull request (antq/jolt) in a repository
  opted in with fleet.json bump.<repo>.automerge, once every check below holds.
  Anything that fails a check is left open for a person, with the reason.

  The checks, all of which must hold:
  - the PR is open, not a draft, opened by the bot from antq/jolt in the same
    repository, its body carries bump/automerge-marker, and every commit on it
    is the bot's;
  - its title names a Jolt version that the canary's latest cell passed for
    this repository (bump/pin-decision);
  - every changed file is a modified workflow file under .github/workflows/,
    and each removed line pairs with an added line that differs only in x.y.z
    version tokens moved to that version. A dropped line, a stripped trailing
    space or any other edit fails this check, which is the point: green CI
    can't be trusted to notice a dropped `exit 1`;
  - the head commit is at least min-age old, and the head sha has at least one
    Actions workflow run, every one completed as success, skipped or neutral.

  The merge itself is a squash pinned to the checked head sha, so a push after
  the checks makes GitHub refuse it."
  (:require [clojure.string :as str]
            [fleet.bump :as bump]
            [fleet.github :as github]))

(def branch "antq/jolt")

(def min-age-ms
  "How old the head commit must be before its workflow runs are trusted to
  have all been created."
  (* 10 60 1000))

;;; --------------------------------------------------------- the diff

(def ^:private version-re #"\d+\.\d+\.\d+")

(defn- skeleton [line] (str/replace line version-re "\u0000"))

(defn line-pair-ok?
  "True when added differs from removed only in x.y.z tokens, at least one
  token changed, and every changed token became target."
  [target removed added]
  (let [pairs (map vector (re-seq version-re removed) (re-seq version-re added))]
    (boolean
     (and (= (skeleton removed) (skeleton added))
          (some (fn [[a b]] (not= a b)) pairs)
          (every? (fn [[a b]] (or (= a b) (= b target))) pairs)))))

(defn- patch-lines [patch]
  (let [ls (str/split-lines patch)]
    {:removed (vec (keep #(when (str/starts-with? % "-") (subs % 1)) ls))
     :added   (vec (keep #(when (str/starts-with? % "+") (subs % 1)) ls))
     :eof?    (boolean (some #(str/starts-with? % "\\") ls))}))

(defn- file-problem [target {:keys [filename status patch]}]
  (cond
    (not= "modified" status)
    (str filename " is " status ", not modified")

    (not (re-matches #"\.github/workflows/[^/]+\.ya?ml" (str filename)))
    (str filename " is not a workflow file")

    (str/blank? patch)
    (str filename " has no patch to check")

    :else
    (let [{:keys [removed added eof?]} (patch-lines patch)]
      (cond
        eof?
        (str filename " touches a line without a final newline")

        (empty? removed)
        (str filename " changes no lines")

        (not= (count removed) (count added))
        (str filename ": " (count removed) " lines removed but " (count added) " added")

        :else
        (when-let [[a] (first (remove (fn [[a b]] (line-pair-ok? target a b))
                                      (map vector removed added)))]
          (str filename ": a changed line differs in more than the Jolt version: "
               (str/trim a)))))))

(defn diff-problem
  "Nil when files (the body of GET pulls/{n}/files) change nothing but the
  Jolt version, to target, in workflow files. Else the first reason it
  doesn't."
  [files target]
  (if (empty? files)
    "the PR changes no files"
    (some #(file-problem target %) files)))

;;; ------------------------------------------------------------ checks

(def ^:private ok-conclusions #{"success" "skipped" "neutral"})

(defn- iso->ms [iso]
  (try (.toEpochMilli (java.time.Instant/parse (str iso))) (catch Exception _ nil)))

(defn checks-problem
  "Nil when the head commit (committed at head-date, ISO) is at least min-age-ms
  old at now-ms and runs (workflow runs for the head sha) are non-empty and all
  completed as success, skipped or neutral. Else :waiting or :refused with a
  reason, as {:outcome :reason}."
  [runs head-date now-ms]
  (let [t (iso->ms head-date)]
    (cond
      (nil? t)
      {:outcome :refused :reason (str "can't read the head commit's date: " head-date)}

      (< (- now-ms t) min-age-ms)
      {:outcome :waiting :reason "head commit is less than 10 minutes old"}

      (empty? runs)
      {:outcome :waiting :reason "no workflow runs for the head commit yet"}

      (some #(not= "completed" (:status %)) runs)
      {:outcome :waiting :reason "workflow runs still in progress"}

      :else
      (when-let [bad (seq (remove #(ok-conclusions (:conclusion %)) runs))]
        {:outcome :refused
         :reason (str "workflow runs did not pass: "
                      (str/join ", " (map #(str (:name %) " " (:conclusion %)) bad)))}))))

;;; --------------------------------------------------------------- PR

(defn target-of
  "The Jolt version a jolt-lane PR title names, else nil."
  [title]
  (second (re-matches #"Bump Jolt to (\d+\.\d+\.\d+)" (str title))))

(defn pr-problem
  "Nil when pr (a pulls list entry) and commits (GET pulls/{n}/commits) are
  the bot's own clean jolt-lane PR, else the reason."
  [pr commits {:keys [owner repo bot-login]}]
  (cond
    (true? (:draft pr)) "the PR is a draft"
    (not= bot-login (get-in pr [:user :login])) "the PR was not opened by the bot"
    (not= branch (get-in pr [:head :ref])) (str "the PR is not from " branch)
    (not= (str owner "/" repo) (get-in pr [:head :repo :full_name])) "the PR comes from another repository"
    (not (str/includes? (str (:body pr)) bump/automerge-marker))
    "the PR body has no automerge marker (the sweep found something to check by hand)"
    (empty? commits) "the PR has no commits"
    (some #(not= bot-login (get-in % [:author :login])) commits)
    "the PR has commits from someone other than the bot"))

;;; ------------------------------------------------------- merge-repo!

(defn- done! [result] (throw (ex-info "merge-repo! finished" {::result result})))

(defn- step [what f]
  (try (f)
       (catch Exception e
         (if (::result (ex-data e))
           (throw e)
           (done! {:outcome :failed
                   :reason (str what " failed: " (or (ex-message e) (str e)))})))))

(defn- merge! [{:keys [gh owner config status bot now-ms dry-run?]} repo]
  (let [conf (get config repo)
        _    (when (:error conf) (done! {:outcome :skipped :reason (:error conf)}))
        _    (when-not (:automerge conf)
               (done! {:outcome :skipped :reason "automerge is off in fleet.json"}))
        base (str "repos/" owner "/" repo)
        pr   (step "listing PRs"
                   #(first ((:get-json gh) (str base "/pulls?head=" owner ":" branch "&state=open"))))
        _    (when-not pr (done! {:outcome :none :reason nil}))
        n    (:number pr)
        url  (:html_url pr)
        refuse! (fn [reason] (done! {:outcome :refused :reason reason :pr-url url}))
        commits (step "listing commits" #((:get-paginated gh) (str base "/pulls/" n "/commits")))
        _    (some-> (pr-problem pr commits {:owner owner :repo repo :bot-login (:login bot)}) refuse!)
        target (target-of (:title pr))
        _    (when-not target (refuse! (str "can't read a Jolt version from the title: " (:title pr))))
        pin  (bump/pin-decision status repo target)
        _    (when-not (:bump? pin) (refuse! (str "canary at jolt " target ": " (:reason pin))))
        files (step "listing files" #((:get-paginated gh) (str base "/pulls/" n "/files")))
        _    (some-> (diff-problem files target) refuse!)
        sha  (get-in pr [:head :sha])
        head (last commits)
        _    (when (not= sha (:sha head))
               (done! {:outcome :waiting :reason "the PR moved while it was being checked" :pr-url url}))
        runs (step "listing workflow runs"
                   #(:workflow_runs ((:get-json gh) (str base "/actions/runs?head_sha=" sha))))
        _    (some-> (checks-problem runs (get-in head [:commit :committer :date]) now-ms)
                     (assoc :pr-url url)
                     done!)]
    (when dry-run?
      (done! {:outcome :dry-run :reason (str "would merge at jolt " target) :pr-url url}))
    (try
      ((:put-json gh) (str base "/pulls/" n "/merge")
                      {:sha sha :merge_method "squash"
                       :commit_title (str (:title pr) " (#" n ")")})
      (catch Exception e
        (let [st (github/status-of e)]
          (done! {:outcome (if (= 409 st) :waiting :blocked)
                  :reason (str "GitHub refused the merge: " (or (ex-message e) (str e))
                               (when-let [b (:body (ex-data e))] (str " " b)))
                  :pr-url url}))))
    (let [del (try ((:delete gh) (str base "/git/refs/heads/" branch)) nil
                   (catch Exception e (str "merged, but deleting " branch " failed: "
                                           (or (ex-message e) (str e)))))]
      {:outcome :merged :reason del :pr-url url})))

(defn merge-repo!
  "Check repo's open antq/jolt PR and merge it when every check in the ns
  docstring holds. Returns {:repo :outcome :reason :pr-url}, outcome one of
  :skipped (not opted in), :none (no open PR), :waiting (checks not done yet),
  :refused (a check failed; a person decides), :blocked (GitHub refused the
  merge, such as the App missing from the review ruleset's bypass list),
  :dry-run, :merged or :failed. It never throws.

  ctx: :gh (client with :get-json :get-paginated :put-json :delete), :owner,
  :config (bump/bump-config), :status (parsed status.json), :bot {:login},
  :now-ms, :dry-run?."
  [ctx repo]
  (let [res (try (merge! ctx repo)
                 (catch Throwable e
                   (or (::result (ex-data e))
                       {:outcome :failed :reason (str "unexpected: " (or (ex-message e) (str e)))})))]
    (into {:repo repo :reason nil :pr-url nil} res)))
