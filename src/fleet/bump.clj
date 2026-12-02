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
  and keeps its own order. Names missing from config throw ex-info with
  :unknown."
  [config requested]
  (if (or (nil? requested) (str/blank? requested))
    (vec (sort (keys config)))
    (let [wanted  (vec (remove str/blank? (str/split requested #"[,\s]+")))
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

(defn jolt-target
  "The highest Jolt version, without a leading v, among the bumped
  jolt-lang/jolt entries. Nil when there are none."
  [classified]
  (some->> (:bump classified)
           (filter #(= "jolt-lang/jolt" (:name %)))
           (map #(strip-v (:latest-version %)))
           seq
           (sort-by version-parts)
           last))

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
