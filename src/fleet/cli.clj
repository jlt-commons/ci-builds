(ns fleet.cli
  "Command-line entry points behind the fleet:* tasks. Each *-main takes its
  arguments (and, where it reads the environment, an env map) and returns an
  exit code; the task wrapper in deps.edn passes it to System/exit. Failures
  print one line to stderr, exit 1, and write no files. Usage errors exit 2."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [fleet.automerge :as automerge]
            [fleet.bump :as bump]
            [fleet.canary :as canary]
            [fleet.collect :as collect]
            [fleet.deps :as deps]
            [fleet.fanout :as fanout]
            [fleet.github :as github]
            [fleet.pins :as pins]
            [fleet.publish :as publish]
            [fleet.refresh :as refresh]
            [fleet.ripple :as ripple]
            [fleet.status :as status]))

(defn- err [& xs] (binding [*out* *err*] (println (str/join " " xs))))

(defn- usage-error [usage msg]
  (err (str "usage: " usage))
  (when msg (err msg))
  2)

(defn- guarded
  "Run f. An integer result is the exit code, anything else counts as 0; an
  exception prints one line and becomes exit 1."
  [who f]
  (try (let [r (f)] (if (integer? r) r 0))
       (catch Exception e
         (err (str who ":") (ex-message e))
         1)))

(defn- now-iso []
  (str (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS)))

(defn- parse-nightly
  "NIGHTLY_JSON / --nightly-json: the literal null, or a JSON object."
  [text]
  (let [v (try (json/parse-string text true)
               (catch Exception _ (throw (ex-info "nightly JSON is not valid JSON" {}))))]
    (when-not (or (nil? v) (map? v))
      (throw (ex-info "nightly JSON must be an object or null" {})))
    v))

(defn- load-fleet [env]
  (refresh/read-json-file (or (get env "FLEET_JSON") "fleet.json") false))

(defn- gh-of [deps] (or (:gh deps) (github/env-client)))

(defn- print-json [rows] (print (refresh/json-str rows)) (flush))

(defn own-pin-main
  "fleet:own-pin: print own-pin.json on stdout."
  ([args] (own-pin-main args (into {} (System/getenv)) {}))
  ([_args env deps]
   (guarded "own-pin" #(print-json (collect/own-pin (gh-of deps) (load-fleet env))))))

(defn uncovered-main
  "fleet:uncovered: print uncovered.json on stdout."
  ([args] (uncovered-main args (into {} (System/getenv)) {}))
  ([_args env deps]
   (guarded "uncovered" #(print-json (collect/uncovered (gh-of deps) (load-fleet env))))))

(def ^:private status-usage
  (str "status --prev-status F --prev-history F --own-pin F --uncovered F\n"
       "       --latest VERSION --nightly-json JSON|null --canary-run URL --now ISO --out-dir D [results.json ...]"))

(def ^:private status-flags
  {"--prev-status" :prev-status "--prev-history" :prev-history "--own-pin" :own-pin
   "--uncovered" :uncovered "--latest" :latest "--nightly-json" :nightly-json
   "--canary-run" :canary-run "--now" :now "--out-dir" :out-dir})

(defn- parse-status-args
  "{:opts m :results [paths]} or {:error msg}."
  [args]
  (loop [args (seq args) opts {} results []]
    (cond
      (nil? args) {:opts opts :results results}
      (= "--" (first args)) {:opts opts :results (into results (rest args))}
      (str/starts-with? (first args) "-")
      (if-let [k (status-flags (first args))]
        (if (next args)
          (recur (nnext args) (assoc opts k (second args)) results)
          {:error (str (first args) " needs a value")})
        {:error (str "unknown flag " (first args))})
      :else (recur (next args) opts (conj results (first args))))))

(defn status-main
  "fleet:status: the pure merge, with its own flags."
  [args]
  (let [{:keys [opts results error]} (parse-status-args args)
        missing (remove opts [:own-pin :uncovered :latest :nightly-json :canary-run :now :out-dir])]
    (cond
      error         (usage-error status-usage error)
      (seq missing) (usage-error status-usage (str "missing " (str/join ", " (map name missing))))
      :else
      (guarded "build-status"
               #(let [{:keys [prev-status prev-history own-pin uncovered latest nightly-json
                              canary-run now out-dir]} opts
                      read (fn [p optional?] (refresh/read-json-file p optional?))
                      built (status/build {:prev-status  (read prev-status true)
                                           :prev-history (read prev-history true)
                                           :own-pin      (read own-pin false)
                                           :uncovered    (read uncovered false)
                                           :latest       latest
                                           :nightly      (parse-nightly nightly-json)
                                           :canary-run   canary-run
                                           :now          now
                                           :results      (mapv (fn [f] (read f false)) results)})]
                  (refresh/write-outputs! out-dir built))))))

(def ^:private refresh-usage "refresh <out-dir> [results.json ...]   (env: LATEST NIGHTLY_JSON CANARY_RUN)")

(defn- require-env
  "The first missing name among names, or nil."
  [env names]
  (first (remove #(seq (get env %)) names)))

(defn- refresh-opts
  "The refresh! options for <out-dir> [results ...] under env. Throws on a
  bad NIGHTLY_JSON."
  [[out-dir & results] env deps]
  (let [fleet (load-fleet env)
        gh    (gh-of deps)]
    {:out-dir       out-dir
     :prev-dir      (get env "PREV_DIR")
     :latest        (or (not-empty (get env "LATEST"))
                        (fanout/resolve-version gh ""))
     :nightly       (parse-nightly (get env "NIGHTLY_JSON"))
     :canary-run    (get env "CANARY_RUN")
     :results-files (vec results)
     :own-pin       #(collect/own-pin gh fleet)
     :uncovered     #(collect/uncovered gh fleet)
     :now           (now-iso)}))

(defn refresh-main
  "fleet:refresh: collect, build and write <out-dir>/status.json and
  history.json. Env: NIGHTLY_JSON, CANARY_RUN (required), LATEST (default: jolt's latest release via the GitHub client), PREV_DIR,
  FLEET_JSON, GH_TOKEN."
  ([args] (refresh-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (if-let [v (require-env env ["NIGHTLY_JSON" "CANARY_RUN"])]
     (do (err (str "refresh-status: " v " is required")) (usage-error refresh-usage nil))
     (if (empty? args)
       (usage-error refresh-usage nil)
       (guarded "refresh-status" #(refresh/refresh! (refresh-opts args env deps)))))))

(defn publish-main
  "fleet:publish: run in a checkout whose origin it can push to. Refreshes
  in-process on every attempt, then commits to origin's status branch."
  ([args] (publish-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (if-let [v (require-env env ["NIGHTLY_JSON" "CANARY_RUN"])]
     (do (err (str "publish-status: " v " is required"))
         (usage-error "publish <out-dir> [results.json ...]   (env: LATEST NIGHTLY_JSON CANARY_RUN)" nil))
     (if (empty? args)
       (usage-error "publish <out-dir> [results.json ...]" nil)
       (guarded "publish-status"
                #(let [[out-dir & results] args
                       base (refresh-opts [out-dir] env deps)
                       res  (publish/publish!
                             {:repo-dir "." :out-dir out-dir :sh publish/sh
                              :rebuild (fn [{:keys [prev-dir out-dir]}]
                                         (refresh/refresh! (assoc base
                                                                  :out-dir out-dir
                                                                  :prev-dir prev-dir
                                                                  :results-files (vec results)
                                                                  :now (now-iso))))})]
                   (println (if (= :unchanged (:result res))
                              "status: unchanged"
                              (str "status: published (attempt " (:attempt res) ")")))))))))

(def ^:private deps-usage "deps [--out FILE]   (env: GH_TOKEN, FLEET_JSON)")

(defn- write-deps! [gh out untagged]
  (let [text (refresh/json-str (deps/collect gh (now-iso) {:untagged untagged}))]
    (if out
      (do (some-> (fs/parent out) fs/create-dirs) (spit out text))
      (do (print text) (flush)))))

(defn deps-main
  "fleet:deps: collect the dependency graph of the jlt-commons and jolt-lang
  repositories and write it as deps.json, to --out FILE or stdout."
  ([args] (deps-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (let [out (when (= ["--out"] (take 1 args)) (second args))]
     (if (and (seq args) (not (and out (= 2 (count args)))))
       (usage-error deps-usage nil)
       (guarded "deps" #(write-deps! (gh-of deps) out (pins/untagged-ids (load-fleet env))))))))

(def ^:private pins-usage "pins --in FILE [--org ORG | --all]   (env: FLEET_JSON)")

(defn- parse-pins-args
  "{:in FILE :org ORG} or {:error msg}. The org defaults to jlt-commons, and
  --all makes it nil."
  [args]
  (loop [[a & more :as xs] args acc {:org "jlt-commons"} org? false all? false]
    (cond
      (empty? xs)
      (cond (nil? (:in acc))   {:error "--in FILE is required"}
            (and org? all?)    {:error "--org and --all cannot be combined"}
            :else              (cond-> acc all? (assoc :org nil)))
      (= "--all" a) (recur more acc org? true)
      (and (= "--in" a) (:in acc)) {:error "--in given twice"}
      (and (#{"--in" "--org"} a) (str/blank? (first more))) {:error (str a " needs a value")}
      (= "--in" a)  (recur (rest more) (assoc acc :in (first more)) org? all?)
      (= "--org" a) (recur (rest more) (assoc acc :org (str/trim (first more))) true all?)
      :else {:error (str "unknown argument " a)})))

(defn- read-deps-json [file]
  (let [g (try (json/parse-string (slurp file) true)
               (catch Exception e (throw (ex-info (str "cannot read " file ": " (ex-message e)) {}))))]
    (when-not (and (map? g) (vector? (:edges g)))
      (throw (ex-info (str file " is not a deps.json") {})))
    g))

(defn pins-main
  "fleet:pins: classify every bare-sha git pin in a deps.json and print the
  rows as JSON. See fleet.pins for the classes."
  ([args] (pins-main args (into {} (System/getenv)) {}))
  ([args env _deps]
   (let [{:keys [error in org]} (parse-pins-args args)]
     (if error
       (usage-error pins-usage error)
       (guarded "pins"
                #(let [g (read-deps-json in)]
                   (print-json (pins/classify g {:org org
                                                 :untagged (pins/untagged-ids (load-fleet env))}))))))))

(def ^:private deps-heartbeat-ms (* 24 3600 1000))

(defn deps-unchanged?
  "Two graphs are the same when they differ only in generated_at, unless the
  old one is a day or more older than the new one, so generated_at keeps
  saying when the job last ran."
  [old new]
  (let [t #(try (.toEpochMilli (java.time.Instant/parse (str (:generated_at %))))
                (catch Exception _ nil))
        a (t old) b (t new)]
    (and (= (dissoc old :generated_at) (dissoc new :generated_at))
         a b (< (- b a) deps-heartbeat-ms))))

(defn deps-publish-main
  "fleet:deps-publish <out-dir>: collect the graph and commit deps.json to
  origin's status branch, leaving status.json and history.json alone."
  ([args] (deps-publish-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (if (not= 1 (count args))
     (usage-error "deps-publish <out-dir>   (env: GH_TOKEN, FLEET_JSON)" nil)
     (guarded "deps-publish"
              #(let [gh  (gh-of deps)
                     untagged (pins/untagged-ids (load-fleet env))
                     res (publish/publish!
                          {:repo-dir "." :out-dir (first args) :sh publish/sh
                           :files ["deps.json"]
                           :unchanged? deps-unchanged?
                           :message "status: update dependency graph"
                           :rebuild (fn [{:keys [out-dir]}]
                                      (write-deps! gh (str out-dir "/deps.json") untagged))})]
                 (println (if (= :unchanged (:result res))
                            "deps: unchanged"
                            (str "deps: published (attempt " (:attempt res) ")"))))))))

(defn fanout-main
  "fleet:fanout [version]: dispatch every fleet project against a jolt
  version and wait. A blank or missing version means jolt's latest release.
  Exit 1 when anything failed or was infra. Env: GH_TOKEN, FLEET_JSON and
  the GITHUB_* variables fan-out writes its outputs to. deps may carry
  :gh, :sh, :sleep and :now fns."
  ([args] (fanout-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (if (> (count args) 1)
     (usage-error "fanout [version]" nil)
     (guarded "fanout"
              #(fanout/run! (merge (select-keys deps [:sh :sleep :now])
                                   {:version  (first args)
                                    :projects (:projects (load-fleet env))
                                    :gh       (gh-of deps)
                                    :env      (fn [k] (get env k))}))))))

(defn- append-output!
  "Append text to the file GITHUB_OUTPUT names, or print it when unset."
  [env text]
  (if-let [path (not-empty (get env "GITHUB_OUTPUT"))]
    (spit path text :append true)
    (print text))
  (flush))

(defn- hours-or-default
  "canary/parse-hours, but a bad value prints a ::warning:: naming the
  variable and falls back to dflt (R29): a typo in a repo variable must not
  stop the plan, and with it the status job, on every event."
  [text dflt var-name]
  (try (canary/parse-hours text dflt var-name)
       (catch Exception e
         (println (str "::warning::" (ex-message e) ", using " dflt))
         dflt)))

(defn- plan!
  "The decide step: read GitHub, work out the plan, write the job outputs."
  [env deps]
  (let [gh        (gh-of deps)
        requested (or (get env "REQUESTED") "")
        event     (get env "EVENT")
        ;; Only a scheduled tick reads the interval at all.
        interval  (if (= "schedule" event)
                    (hours-or-default (get env "INTERVAL_HOURS") 0 "CANARY_INTERVAL_HOURS")
                    0)
        retry     (if (= "schedule" event)
                    (hours-or-default (get env "RETRY_HOURS") canary/default-retry-hours "CANARY_RETRY_HOURS")
                    canary/default-retry-hours)
        max-age   (hours-or-default (get env "NIGHTLY_MAX_AGE_HOURS") 48 "NIGHTLY_MAX_AGE_HOURS")
        repo      (get env "GITHUB_REPOSITORY")
        in        (merge {:requested      requested
                          :event          event
                          :interval-hours interval
                          :retry-hours    retry
                          :max-age-hours  max-age
                          :now            (now-iso)}
                         (canary/gather gh requested))
        in        (cond-> in
                    (canary/needs-last-built-at? in) (assoc :last-built-at (canary/last-built-at gh repo)))
        result    (canary/plan in)]
    (println (if (str/blank? requested)
               (str "testing " (json/generate-string (:versions result)))
               (str "manual dispatch, testing " requested " only")))
    (println (:nightly result))
    (append-output! env (canary/outputs-text result))))

(defn- final!
  "The final-decision step: both gates into the job's `proceed`."
  [env]
  (let [{:keys [proceed log]} (canary/final-decision {:interval-ok   (get env "INTERVAL_OK")
                                                      :already-green (get env "ALREADY_GREEN")
                                                      :already-tried (get env "ALREADY_TRIED")
                                                      :reason        (get env "REASON")
                                                      :key           (get env "KEY")})]
    (append-output! env (str "proceed=" proceed "\n"))
    (println log)))

(defn plan-main
  "fleet:plan: the canary plan job's decide step. With --final, the step
  after the change-gate cache lookup. Env for the decide step: REQUESTED,
  EVENT, INTERVAL_HOURS, RETRY_HOURS, NIGHTLY_MAX_AGE_HOURS,
  GITHUB_REPOSITORY, GH_TOKEN, GITHUB_OUTPUT. Env for --final: INTERVAL_OK,
  ALREADY_GREEN, ALREADY_TRIED, REASON, KEY."
  ([args] (plan-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (case (vec args)
     []          (guarded "plan" #(plan! env deps))
     ["--final"] (guarded "plan" #(final! env))
     (usage-error "plan [--final]" nil))))

(defn- read-results
  "Every results.json at or under dir, parsed. A missing dir is no results.

  With one version tested there is one artifact, and download-artifact unpacks
  that straight into dir. `**/results.json` alone does not match a file there."
  [dir]
  (if (fs/exists? dir)
    (mapv #(refresh/read-json-file (str %) false)
          (sort (map str (fs/glob dir "{results.json,**/results.json}"))))
    []))

(defn report-main
  "fleet:report [results-dir]: open, update or close the canary issue from the
  merged results.json files (default dir: results). Env: RESULT (the fleet
  job's result), VERSIONS, NIGHTLY, RUN_URL, GITHUB_REPOSITORY,
  GITHUB_RUN_ID, GH_TOKEN."
  ([args] (report-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (if (> (count args) 1)
     (usage-error "report [results-dir]" nil)
     (if-let [v (require-env env ["GITHUB_REPOSITORY" "VERSIONS" "RUN_URL"])]
       (do (err (str "report: " v " is required")) (usage-error "report [results-dir]" nil))
       (guarded "report"
                #(canary/report! {:gh           (gh-of deps)
                                  :repo         (get env "GITHUB_REPOSITORY")
                                  :results      (read-results (or (first args) "results"))
                                  :fleet-result (get env "RESULT")
                                  :versions     (get env "VERSIONS")
                                  :nightly      (get env "NIGHTLY")
                                  :run-url      (get env "RUN_URL")
                                  :run-id       (get env "GITHUB_RUN_ID")}))))))

(defn bump-trigger-main
  "fleet:bump-trigger: whether the canary should start the bump sweep now.
  Writes ready=true|false and passed=<JSON array> to GITHUB_OUTPUT (printed
  when unset) and logs the reason to stderr. Ready means at least one project's
  latest cell passed on LATEST, so the sweep would move a Jolt pin.
  Env: STATUS_JSON, LATEST."
  ([args] (bump-trigger-main args (into {} (System/getenv)) {}))
  ([_args env _deps]
   (guarded "bump-trigger"
            #(let [latest (get env "LATEST")
                   status (refresh/read-json-file (get env "STATUS_JSON") false)
                   passed (bump/passed-on status latest)
                   ready? (boolean (seq passed))]
               (err (if ready?
                      (str "READY: the canary passed jolt " latest " for " (str/join ", " passed))
                      (str "NOT READY: no project has passed jolt " (or (not-empty latest) "(none)") " yet")))
               (append-output! env (str "ready=" ready? "\n"
                                        "passed=" (json/generate-string passed) "\n"))
               0))))

(defn- ripple-mode?
  "RIPPLE=true, the literal string, selects the ripple block of fleet.json."
  [env]
  (= "true" (get env "RIPPLE")))

(def ^:private ripple-usage "ripple --new FILE [--old FILE] [--all]   (env: FLEET_JSON)")

(defn- parse-ripple-args
  "{:new FILE :old FILE-or-nil :all? bool} or {:error msg}."
  [args]
  (loop [[a & more :as xs] args acc {:all? false}]
    (cond
      (empty? xs) (if (:new acc) acc {:error "--new FILE is required"})
      (= "--all" a) (recur more (assoc acc :all? true))
      (and (#{"--new" "--old"} a) (str/blank? (first more))) {:error (str a " needs a value")}
      (= "--new" a) (recur (rest more) (assoc acc :new (first more)))
      (= "--old" a) (recur (rest more) (assoc acc :old (first more)))
      :else {:error (str "unknown argument " a)})))

(defn- ripple-summary [{:keys [runs skipped]}]
  (str "### Ripple plan\n\n"
       (if (empty? runs)
         "No repo has ripple work.\n"
         (str "| repo | lane | focus | notes |\n|---|---|---|---|\n"
              (str/join "" (for [{:keys [repo lane focus notes]} runs]
                             (str "| " repo " | " (name lane) " | " (str/join ", " focus) " | "
                                  (str/join "; " (for [{:keys [from tag wave waves]} notes]
                                                   (str from " " tag " (wave " wave " of " waves ")")))
                                  " |\n")))))
       (when (seq skipped)
         (str "\nSkipped:\n\n"
              (str/join "" (for [{:keys [from to reason]} skipped]
                             (str "- " from " to " to ": " reason "\n")))))))

(defn ripple-main
  "fleet:ripple --new FILE [--old FILE] [--all]: plan the ripple runs for the
  new deps.json and print one JSON line {repos, runs, skipped}, repos being
  those whose run differs from the old plan. A missing or unreadable --old
  (or none) means an empty old plan; --all ignores --old. Appends repos=<list>
  to GITHUB_OUTPUT and a markdown summary to GITHUB_STEP_SUMMARY when set.
  Env: FLEET_JSON, GITHUB_OUTPUT, GITHUB_STEP_SUMMARY."
  ([args] (ripple-main args (into {} (System/getenv)) {}))
  ([args env _deps]
   (let [{:keys [error] :as parsed} (parse-ripple-args args)]
     (if error
       (usage-error ripple-usage error)
       (guarded "ripple"
                #(let [fleet (load-fleet env)
                       opts  {:config      (ripple/ripple-config fleet)
                              :bump-repos  (set (keys (bump/bump-config fleet)))
                              :hold        (ripple/hold-ids fleet)}
                       _ (doseq [[repo conf] (sort-by key (:config opts))
                                 :when (:error conf)]
                           (err (str "::warning::ripple " repo ": " (:error conf))))
                       new-plan (ripple/plan (read-deps-json (:new parsed)) opts)
                       old-fail (atom nil)
                       old-graph (when-not (:all? parsed)
                                   (try (some-> (:old parsed) read-deps-json)
                                        (catch Exception e (reset! old-fail (ex-message e)) nil)))
                       _ (when (and (not (:all? parsed)) (nil? old-graph))
                           (err (if (:old parsed)
                                  (str "ripple: no previous deps.json (" @old-fail "), planning every repo")
                                  "ripple: no previous deps.json, planning every repo")))
                       old-plan (if old-graph
                                  (ripple/plan old-graph opts)
                                  {:runs [] :skipped []})
                       repos (ripple/changed-repos old-plan new-plan)]
                   (println (json/generate-string {:repos repos
                                                   :runs (:runs new-plan)
                                                   :skipped (:skipped new-plan)}))
                   (when-let [path (not-empty (get env "GITHUB_OUTPUT"))]
                     (spit path (str "repos=" (str/join "," repos) "\n") :append true))
                   (when-let [path (not-empty (get env "GITHUB_STEP_SUMMARY"))]
                     (spit path (ripple-summary new-plan) :append true))
                   0))))))

(defn bump-repos-main
  "fleet:bump-repos [--automerge]: print the repositories to sweep as one JSON
  array line, for a matrix. With --automerge, only those whose fleet.json
  entry sets automerge. Env: FLEET_JSON, REPOS (blank means every configured
  repo), RIPPLE=true (select from the ripple block instead). Unknown names print to stderr and exit 2."
  ([args] (bump-repos-main args (into {} (System/getenv)) {}))
  ([args env _deps]
   (try
     (let [fleet  (load-fleet env)
           config (if (ripple-mode? env) (ripple/ripple-config fleet) (bump/bump-config fleet))
           ripple? (ripple-mode? env)
           requested (vec (distinct (remove str/blank? (str/split (or (get env "REPOS") "") #"[,\s]+"))))
           missing (if (and ripple? (seq requested))
                     (vec (remove #(contains? config %) requested))
                     [])
           _ (doseq [n missing]
               (err (str "::warning::ripple: " n " is no longer in the ripple block, skipped")))
           repos  (if (seq missing)
                    (vec (remove (set missing) requested))
                    (bump/select-repos config (get env "REPOS")))]
       (println (json/generate-string
                 (if (some #{"--automerge"} args)
                   (filterv #(:automerge (get config %)) repos)
                   repos)))
       0)
     (catch clojure.lang.ExceptionInfo e
       (if (:unknown (ex-data e))
         (do (err (ex-message e)) 2)
         (do (err "bump-repos:" (ex-message e)) 1)))
     (catch Exception e
       (err "bump-repos:" (ex-message e))
       1))))

(def ^:private bump-usage
  (str "bump <repo>   (env: GH_TOKEN BOT_LOGIN BOT_ID YEESUN_BIN WRITE_AUTH READ_AUTH STATUS_JSON"
       " [OWNER FLEET_JSON DRY_RUN RUNNER_TEMP LANES=jolt,deps RIPPLE=true DEPS_JSON])"))

(defn- parse-lanes
  "The lanes named by the LANES env value: a comma list of jolt, deps and
  pins. Nil or blank gives [:jolt :deps]. Names are trimmed, duplicates
  collapse to their first place and order is kept. Returns {:lanes [..]} or
  {:error msg} for an unknown or empty name."
  [value]
  (if (str/blank? value)
    {:lanes [:jolt :deps]}
    (let [names (mapv str/trim (str/split value #"," -1))
          bad   (first (remove #{"jolt" "deps" "pins"} names))]
      (cond
        (= "" bad) {:error "bump: empty lane name in LANES"}
        bad        {:error (str "bump: unknown lane " bad)}
        :else      {:lanes (mapv keyword (distinct names))}))))

(defn- git-env
  "Environment for git that sends each header in headers to github.com over
  https, and with rewrite? also rewrites git@github.com: URLs to https."
  [header rewrite?]
  (cond-> {"GIT_CONFIG_COUNT" (if rewrite? "2" "1")
           "GIT_CONFIG_KEY_0" "http.https://github.com/.extraheader"
           "GIT_CONFIG_VALUE_0" header
           "GIT_TERMINAL_PROMPT" "0"}
    rewrite? (assoc "GIT_CONFIG_KEY_1" "url.https://github.com/.insteadOf"
                    "GIT_CONFIG_VALUE_1" "git@github.com:")))

(defn- yeesun-bin?
  "True when path is absolute and names an executable file. The sweep runs it
  from inside each clone, so a relative path could pick up the clone's file."
  [path]
  (and (fs/absolute? path) (fs/regular-file? path) (fs/executable? path)))

(defn- bump-ctx [env deps config]
  {:gh        (gh-of deps)
   :owner     (or (not-empty (get env "OWNER")) "jlt-commons")
   :config    config
   :status    (refresh/read-json-file (get env "STATUS_JSON") false)
   :bot       {:login (get env "BOT_LOGIN") :id (get env "BOT_ID")}
   ;; A standalone binary: it reads the cloned repo's files and never loads its
   ;; code or its :jolt/native libraries, as `jolt -M -m antq.core` would.
   :antq-cmd  [(get env "YEESUN_BIN")]
   :write-env (git-env (get env "WRITE_AUTH") false)
   :read-env  (git-env (get env "READ_AUTH") true)
   :work-dir  (or (not-empty (get env "RUNNER_TEMP")) (str (fs/create-temp-dir)))
   :dry-run?  (not= "false" (get env "DRY_RUN"))})

(defn- pins-stall-hint
  "What to do about a stalled ripple pins lane, given the lane's skip reason
  (nil when yeesun found nothing to tag)."
  [reason]
  (cond
    (nil? reason)
    "Add the :git/tag by hand."

    (= reason bump/skip-no-rule)
    "Add the bump review ruleset to its default branch (README, \"To opt a project in\", step 1)."

    (str/includes? reason "closed without merging")
    "Delete antq/pins to re-enable the lane, or add the :git/tag by hand."

    :else
    "Fix the cause above, or add the :git/tag by hand."))

(defn bump-main
  "fleet:bump <repo>: run one repository through the lanes of the bump sweep
  named by LANES (default jolt,deps; pins is the third), in the order given,
  and print each lane's result as one JSON line. Exit 1 when any lane is
  :failed, else 0. An unknown or empty lane name exits 2.
  Env: GH_TOKEN, BOT_LOGIN, BOT_ID, YEESUN_BIN, WRITE_AUTH, READ_AUTH,
  STATUS_JSON (all required), OWNER (default jlt-commons), FLEET_JSON,
  DRY_RUN (only \"false\" makes a real run; anything else is a dry run),
  RUNNER_TEMP (work dir), LANES (comma list of jolt, deps, pins)."
  ([args] (bump-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (let [parsed (parse-lanes (get env "LANES"))]
     (if-let [v (require-env env ["GH_TOKEN" "BOT_LOGIN" "BOT_ID" "YEESUN_BIN"
                                  "WRITE_AUTH" "READ_AUTH" "STATUS_JSON"])]
       (do (err (str "bump: " v " is required")) (usage-error bump-usage nil))
       (cond
         (not (yeesun-bin? (get env "YEESUN_BIN")))
         (do (err "bump: YEESUN_BIN must be the absolute path of an executable file")
             (usage-error bump-usage nil))

         (not= 1 (count args))
         (usage-error bump-usage nil)

         (:error parsed)
         (do (err (:error parsed)) 2)

         (and (ripple-mode? env) (str/blank? (get env "DEPS_JSON")))
         (do (err "bump: DEPS_JSON is required when RIPPLE=true") (usage-error bump-usage nil))

         :else
         (guarded "bump"
                  #(let [repo    (first args)
                         ripple? (ripple-mode? env)
                         fleet   (load-fleet env)
                         config  (if ripple? (ripple/ripple-config fleet) (bump/bump-config fleet))]
                     (if-not (contains? config repo)
                       (do (err (str "bump: unknown repo " repo)) 2)
                       (let [out *out*
                             run (when ripple?
                                   (->> (ripple/plan (read-deps-json (get env "DEPS_JSON"))
                                                     {:config     config
                                                      :bump-repos (set (keys (bump/bump-config fleet)))
                                                      :hold       (ripple/hold-ids fleet)})
                                        :runs
                                        (filter (fn [r] (= repo (:repo r))))
                                        first))
                             ctx (cond-> (bump-ctx env deps config)
                                   run (assoc :focus (:focus run) :notes (:notes run)))
                             lanes (if ripple? (when run [(:lane run)]) (:lanes parsed))
                             ;; A dry run prints the diff and PR body; keep them
                             ;; off stdout so it holds only the JSON lines.
                             results (if (and ripple? (nil? run))
                                       [{:repo repo :lane :deps :outcome :no-change
                                         :reason (str "nothing ready for " repo) :pr-url nil}]
                                       (binding [*out* *err*]
                                         (mapv #(bump/bump-repo! ctx repo %) lanes)))]
                         (doseq [res results]
                           (when (= :skipped (:outcome res))
                             (err (str "::warning::bump " repo " (" (name (:lane res)) "): " (:reason res))))
                           (when (and ripple? run (= :pins (:lane run))
                                      (#{:skipped :no-change} (:outcome res)))
                             (err (str "::warning::ripple " repo ": the pins lane can't proceed ("
                                       (or (:reason res) "nothing to tag")
                                       "), so its deps edges wait. " (pins-stall-hint (:reason res)))))
                           (binding [*out* out] (println (json/generate-string res))))
                         (if (some #(= :failed (:outcome %)) results) 1 0))))))))))

(def ^:private automerge-usage
  "automerge <repo>   (env: GH_TOKEN BOT_LOGIN STATUS_JSON [OWNER FLEET_JSON DRY_RUN])")

(defn automerge-main
  "fleet:automerge <repo>: merge repo's open antq/jolt PR when every check in
  fleet.automerge holds, and print the result as one JSON line. Exit 1 for
  :failed, else 0; :refused and :blocked also print a ::warning. Env:
  GH_TOKEN, BOT_LOGIN, STATUS_JSON (all required), OWNER (default
  jlt-commons), FLEET_JSON, DRY_RUN (only \"false\" merges)."
  ([args] (automerge-main args (into {} (System/getenv)) {}))
  ([args env deps]
   (if-let [v (require-env env ["GH_TOKEN" "BOT_LOGIN" "STATUS_JSON"])]
     (do (err (str "automerge: " v " is required")) (usage-error automerge-usage nil))
     (if (not= 1 (count args))
       (usage-error automerge-usage nil)
       (guarded "automerge"
                #(let [repo   (first args)
                       config (bump/bump-config (load-fleet env))]
                   (if-not (contains? config repo)
                     (do (err (str "automerge: unknown repo " repo)) 2)
                     (let [res (automerge/merge-repo!
                                {:gh       (gh-of deps)
                                 :owner    (or (not-empty (get env "OWNER")) "jlt-commons")
                                 :config   config
                                 :status   (refresh/read-json-file (get env "STATUS_JSON") false)
                                 :bot      {:login (get env "BOT_LOGIN")}
                                 :now-ms   (or (:now-ms deps) (System/currentTimeMillis))
                                 :dry-run? (not= "false" (get env "DRY_RUN"))}
                                repo)]
                       (when (#{:refused :blocked :skipped} (:outcome res))
                         (err (str "::warning::automerge " repo ": " (:reason res))))
                       (println (json/generate-string res))
                       (if (= :failed (:outcome res)) 1 0)))))))))
