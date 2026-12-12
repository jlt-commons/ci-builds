(ns fleet.pins
  "Bare-sha git pins in deps.json, sorted into the classes the ripple
  migration needs. A pin is bare when it has a :sha and neither a :tag nor a
  :ref.

    a           the sha is a tag's commit, so the tag can be added
    b           the library has tags, but the sha sits between releases
    c           the library has no tags
    c-accepted  like c, and fleet.json lists the library under :untagged"
  (:require [clojure.string :as str]))

(defn untagged-ids
  "The library ids listed under :untagged in fleet.json (a map of id to the
  reason), as a set."
  [fleet]
  (let [u (:untagged fleet)]
    (cond
      (nil? u) #{}
      (map? u) (into #{} (map #(if (keyword? %) (subs (str %) 1) (str %))) (keys u))
      :else    (throw (ex-info "fleet.json untagged must be an object" {})))))

(defn- bare? [{:keys [sha tag ref]}]
  (and sha (nil? tag) (nil? ref)))

(defn- pin-class [lib untagged resolved]
  (cond
    resolved                                   "a"
    (and (nil? (get-in lib [:latest :tag]))
         (contains? (into #{} (map str/lower-case) untagged) (str/lower-case (:id lib))))       "c-accepted"
    (nil? (get-in lib [:latest :tag]))         "c"
    :else                                      "b"))

(defn classify
  "One row per bare-sha pin in graph (deps.json with keyword keys):
  {:dependent :library :dep :path :file :sha :class :tag}, sorted by dependent,
  library and path. :tag is the resolved tag for class a, else nil. org keeps
  only dependents under that organization, nil keeps all. untagged is a set of
  library ids."
  [graph {:keys [org untagged]}]
  (let [libs   (into {} (map (juxt :id identity)) (:libraries graph))
        prefix (when org (str org "/"))]
    (->> (:edges graph)
         (filter #(or (nil? prefix) (.startsWith (str (:to %)) prefix)))
         (mapcat (fn [{:keys [from to pins]}]
                   (for [pin pins :when (bare? pin)]
                     {:dependent to
                      :library   from
                      :dep       (:dep pin)
                      :path      (:path pin)
                      :file      (:file pin)
                      :sha       (:sha pin)
                      :class     (pin-class (get libs from) (or untagged #{}) (:resolved pin))
                      :tag       (:resolved pin)})))
         (sort-by (juxt :dependent :library :path))
         vec)))
