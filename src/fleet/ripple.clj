(ns fleet.ripple
  "The ripple plan. From a deps.json graph and the ripple and hold blocks of
  fleet.json it works out, per dependent repository, which lane a ready edge
  can use and why the others are skipped. Pure: no network, no files.

  A ready edge into an opted-in jlt-commons repo wants the pins lane when a
  pin is a bare sha on a tag's commit, and the deps lane otherwise. A repo
  with any pins edge runs the pins lane first and its deps edges wait for the
  next dispatch."
  (:require [clojure.string :as str]
            [fleet.bump :as bump]))

(defn ripple-config
  "The ripple block of a parsed fleet.json as {\"repo\" {:reviewers [..]
  :automerge false} | {:error ..}}. Absent gives {}, a non-object throws."
  [fleet]
  (let [block (:ripple fleet)]
    (when-not (or (nil? block) (map? block))
      (throw (ex-info "fleet.json ripple must be an object" {})))
    (into {}
          (map (fn [[repo conf]] [repo (cond-> conf (not (:error conf)) (assoc :automerge false))]))
          (bump/reviewers-config block "ripple"))))

(defn hold-ids
  "The library ids listed under hold in fleet.json, lower-cased, as a set.
  Absent gives #{}, anything but an array of strings throws."
  [fleet]
  (let [h (:hold fleet)]
    (cond
      (nil? h) #{}
      (and (sequential? h) (every? string? h)) (into #{} (map str/lower-case) h)
      :else (throw (ex-info "fleet.json hold must be an array of strings" {})))))

(defn- repo-name [id] (second (str/split id #"/" 2)))

(defn- skip-reason
  "Why a ready edge is not acted on, or nil."
  [{:keys [from to pins]} {:keys [config hold]}]
  (let [cfg (get config (repo-name to))]
    (cond
      (not (str/starts-with? to "jlt-commons/"))                    "jolt-lang dependent (P5)"
      (or (contains? hold (str/lower-case from))
          (contains? hold (str/lower-case to)))                     "held"
      (or (nil? cfg) (:error cfg))                                  "not opted in"
      (some #(and (nil? (:tag %)) (nil? (:resolved %))) pins)       "bare sha between tags"
      :else nil)))

(defn- edge-lane [{:keys [pins]}]
  (if (some #(nil? (:tag %)) pins) :pins :deps))

(defn- note [graph {:keys [from to latest]}]
  (let [waves (:waves (first (filter #(= from (:id %)) (:libraries graph))))
        idx   (first (keep-indexed (fn [i w] (when (some #{to} w) (inc i))) waves))]
    {:from from :tag (:tag latest) :wave idx :waves (count waves)}))

(defn plan
  "The ripple plan for graph (deps.json with keyword keys). opts is {:config
  ripple-config :bump-repos #{repo} :hold #{lower-cased id}}. Returns {:runs
  [...] :skipped [...]}, runs sorted by :repo and skipped by [:from :to]."
  [graph {:keys [bump-repos] :as opts}]
  (let [classified (map (fn [e] [e (skip-reason e opts)]) (:ready graph))
        skipped    (->> classified
                        (filter second)
                        (map (fn [[e r]] {:from (:from e) :to (:to e) :reason r}))
                        (sort-by (juxt :from :to))
                        vec)
        by-repo    (group-by (comp repo-name :to) (map first (remove second classified)))
        runs       (for [[repo edges] by-repo
                         :let [lane (if (some #(= :pins (edge-lane %)) edges) :pins :deps)]]
                     {:repo  repo
                      :lane  lane
                      :focus (if (or (= lane :pins) (contains? bump-repos repo))
                               []
                               (->> edges (mapcat :pins) (map :dep) distinct sort vec))
                      :notes (mapv #(note graph %) (sort-by (juxt :from :to) edges))})]
    {:runs (vec (sort-by :repo runs)) :skipped skipped}))

(defn- comparable-run
  "A run without the :wave and :waves of its notes, which only describe the
  downstream graph and don't change what the run does."
  [run]
  (some-> run (update :notes (fn [ns] (mapv #(dissoc % :wave :waves) ns)))))

(defn changed-repos
  "The repos with a run in new-plan that differs from their run in old-plan,
  ignoring :wave and :waves in the notes. A repo absent from old-plan counts
  as different. Sorted."
  [old-plan new-plan]
  (let [old (into {} (map (juxt :repo comparable-run)) (:runs old-plan))]
    (vec (sort (for [r (:runs new-plan)
                     :when (not= (comparable-run r) (get old (:repo r)))]
                 (:repo r))))))
