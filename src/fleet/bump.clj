(ns fleet.bump
  "The daily bump sweep. yeesun, a fork of antq that understands Jolt pins,
  runs over each opted-in Jolt project repository and the sweep opens one pull
  request per repository for a human to review. It never merges.

  This namespace holds the pure parts: reading the bump block of fleet.json,
  sorting an antq JSON report into what to bump, what to hold and what could
  not be resolved, and deciding whether the Jolt pin itself may move. The Jolt
  pin only moves to a version the canary has already passed for that
  repository."
  (:require [clojure.string :as str]))

;;; ------------------------------------------------------------- config

(def ^:private no-reviewers "no reviewers in fleet.json bump.<repo>")

(defn- valid-reviewers? [reviewers]
  (and (vector? reviewers)
       (seq reviewers)
       (every? #(and (string? %) (not (str/blank? %))) reviewers)))

(defn bump-config
  "The bump block of a parsed fleet.json as {\"repo\" {:reviewers [..]}}. A
  repository without usable reviewers (missing, not a vector, empty, or with a
  blank or non-string entry) maps to {:error ..} and never to a default
  reviewer. An absent or nil block gives {}."
  [fleet]
  (into {}
        (map (fn [[repo conf]]
               [(name repo)
                (if (valid-reviewers? (:reviewers conf))
                  {:reviewers (:reviewers conf)}
                  {:error no-reviewers})]))
        (:bump fleet)))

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
  "What the sweep does with antq/bump: :create, :refresh (with the open PR's
  number) or :skip (with a reason). A branch whose latest PR was closed
  unmerged, or that carries a commit from anyone but the bot, is left alone."
  [{:keys [branch-exists? latest-pr commit-logins bot-login]}]
  (let [closed-unmerged? (and latest-pr
                              (= "closed" (:state latest-pr))
                              (nil? (:merged_at latest-pr)))]
    (cond
      (and branch-exists? closed-unmerged?)
      {:action :skip :pr-number (:number latest-pr)
       :reason (str "bump PR #" (:number latest-pr)
                    " was closed without merging; delete antq/bump to re-enable")}

      (and branch-exists? (some #(not= bot-login %) commit-logins))
      {:action :skip :pr-number nil
       :reason "antq/bump has commits from someone other than the bot"}

      (and latest-pr (= "open" (:state latest-pr)))
      {:action :refresh :pr-number (:number latest-pr) :reason nil}

      :else
      {:action :create :pr-number nil :reason nil})))

;;; ------------------------------------------------------------- PR text

(def pr-title "Bump Jolt deps")

(def ^:private opening
  "Opened by the ci-builds bump sweep. It never merges. If you push to antq/bump, the sweep stops refreshing it. If you close this PR without merging, the sweep leaves this repo alone until the branch is deleted.")

(def ^:private closing
  "Green CI here means this project's checks passed on these versions. It doesn't mean the bump is safe to merge. The reviewer decides.")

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

(defn- bumped-table [bumped]
  (str "| dep | from | to | changes |\n| --- | --- | --- | --- |\n"
       (str/join "\n"
                 (map (fn [e]
                        (str "| " (:name e) " | " (:version e) " | " (:latest-version e)
                             " | " (changes-cell e) " |"))
                      bumped))))

(defn- not-bumped-bullet [{:keys [name version latest-version type]}]
  (if (= "git-sha" type)
    (str "- " name ": newer commits exist (pinned by sha, so the sweep leaves it)")
    (str "- " name ": " version " → " latest-version " (" type ", held back in Jolt mode)")))

(defn pr-body
  "The pull request body, markdown. bumped, held and unresolved are classified
  report entries (the caller drops jolt-lang/jolt from bumped when the pin is
  held), pin is the pin-decision and target the Jolt version in play."
  [{:keys [bumped held unresolved pin target]}]
  (let [held (filter #(not= (:version %) (:latest-version %)) held)]
    (str/join
     "\n\n"
     (cond-> [opening
              (str "### Bumped\n\n" (bumped-table bumped))]
       target
       (conj (str "### Jolt\n\n"
                  (if (:bump? pin)
                    (str "Jolt pin moved to " target
                         "; the fleet canary passed at that version (https://jlt-commons.github.io/fleet/).")
                    (str "Jolt pin not moved: " (:reason pin) "."))))
       (seq held)
       (conj (str "### Not bumped\n\n" (str/join "\n" (map not-bumped-bullet held))))
       (seq unresolved)
       (conj (str "### Couldn't check\n\n"
                  (str/join "\n" (map #(str "- " (:name %)) unresolved))))
       true
       (conj closing)))))
