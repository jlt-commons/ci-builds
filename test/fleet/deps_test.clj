(ns fleet.deps-test
  "The dependency graph. Repositories are GraphQL-shaped maps built inline,
  and the fetcher runs over a stub post fn, so nothing touches the network."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleet.deps :as deps]))

(defn- sha [c] (apply str (repeat 40 c)))

(defn- repo
  "A repository node as the GraphQL query returns it."
  [org name & {:keys [deps bb tags head private archived fork]}]
  {:name name :url (str "https://github.com/" org "/" name)
   :isPrivate (boolean private) :isArchived (boolean archived) :isFork (boolean fork)
   :defaultBranchRef {:name "main" :target {:oid (or head (sha "f"))}}
   :deps (when deps {:text deps})
   :bb (when bb {:text bb})
   :refs {:nodes (mapv (fn [[t s annotated?]]
                         {:name t :target (if annotated?
                                            {:oid (sha "9") :target {:oid s}}
                                            {:oid s})})
                       tags)}})

(def a-deps "{:deps {}}")
(def b-deps
  "{:deps {io.github.jlt-commons/a {:git/url \"https://github.com/jlt-commons/a.git\"
                                     :git/tag \"v0.1.0\" :git/sha \"1111111\"}}}")
(def c-deps
  ";; c pins b by sha only, and a by symbol under an alias
   {:deps {io.github.jlt-commons/b {:git/sha \"2222222222222222222222222222222222222222\"}}
    :aliases {:test {:extra-deps {io.github.jlt-commons/a {:git/tag \"v0.2.0\" :git/sha \"3333333\"}}}}}")
(def d-deps
  "{:deps {jolt-lang/time {:git/url \"git@github.com:jolt-lang/time\" :git/sha \"4444444444444444444444444444444444444444\"}
          org.clojure/data.json {:mvn/version \"2.5.0\"}
          local/thing {:local/root \"../thing\"}}}")

(def nodes
  {"jlt-commons" [(repo "jlt-commons" "a" :deps a-deps
                        :tags [["v0.2.0" (sha "3")] ["v0.1.0" (sha "1")] ["v1" (sha "3")]])
                  (repo "jlt-commons" "b" :deps b-deps :tags [["v0.3.0" (sha "2") true]])
                  (repo "jlt-commons" "c" :deps c-deps)
                  (repo "jlt-commons" "secret" :deps b-deps :private true)
                  (repo "jlt-commons" "old" :deps b-deps :archived true)
                  (repo "jlt-commons" "docs")]
   "jolt-lang"   [(repo "jolt-lang" "time" :deps "{:deps {}}" :head (sha "5"))
                  (repo "jolt-lang" "d" :deps d-deps)]})

(defn- graph [] (deps/build-graph (mapcat (fn [[org ns]] (map #(deps/repo-row org %) ns)) nodes)
                                  "2026-11-20T00:00:00Z"))

(defn- lib [g id] (first (filter #(= id (:id %)) (:libraries g))))

(defn- edge [g from to] (first (filter #(and (= from (:from %)) (= to (:to %))) (:edges g))))

(deftest semver-orders-numerically-and-ignores-moving-tags
  (is (= [0 10 0] (deps/semver "v0.10.0")))
  (is (= [0 6 0] (deps/semver "0.6.0")))
  (is (nil? (deps/semver "v1")))
  (is (nil? (deps/semver "vnightly")))
  (is (= "v0.10.0" (:name (deps/latest-tag [{:name "v0.9.0"} {:name "v0.10.0"} {:name "v1"}]))))
  (is (nil? (deps/latest-tag [{:name "v1"} {:name "nightly"}]))))

(deftest coordinates-resolve-by-url-then-by-symbol
  (is (= "jolt-lang/time" (deps/coord-repo 'x/y {:git/url "git@github.com:jolt-lang/time"})))
  (is (= "jlt-commons/a" (deps/coord-repo 'x/y {:git/url "https://github.com/jlt-commons/a.git/"})))
  (is (= "jlt-commons/b" (deps/coord-repo 'io.github.jlt-commons/b {:git/sha "x"})))
  (is (= "jolt-lang/time" (deps/coord-repo 'com.github.jolt-lang/time {:git/tag "v1"})))
  (is (nil? (deps/coord-repo 'org.clojure/data.json {:mvn/version "2.5.0"})))
  (is (nil? (deps/coord-repo 'local/thing {:local/root "../thing"}))))

(deftest public-active-repositories-become-libraries
  (let [g (graph)
        ids (set (map :id (:libraries g)))]
    (is (= 1 (:schema g)))
    (is (= #{"jlt-commons/a" "jlt-commons/b" "jlt-commons/c" "jlt-commons/docs"
             "jolt-lang/time" "jolt-lang/d"} ids)
        "private and archived repositories are left out")
    (testing "the latest release is the highest semver tag, annotated tags peeled"
      (is (= {:tag "v0.2.0" :sha (sha "3")} (:latest (lib g "jlt-commons/a"))))
      (is (= {:tag "v0.3.0" :sha (sha "2")} (:latest (lib g "jlt-commons/b")))))
    (testing "an untagged repository's latest is its default branch head"
      (is (= {:tag nil :sha (sha "5")} (:latest (lib g "jolt-lang/time")))))
    (is (false? (:has_deps (lib g "jlt-commons/docs"))))
    (testing "an updater can clone each library and knows its branch"
      (is (= "https://github.com/jlt-commons/a.git" (:git_url (lib g "jlt-commons/a"))))
      (is (= "main" (:default_branch (lib g "jlt-commons/a")))))))

(deftest edges-point-from-dependency-to-dependent-with-pin-state
  (let [g (graph)]
    (testing "a tag older than the latest is behind"
      (let [e (edge g "jlt-commons/a" "jlt-commons/b")]
        (is (= "behind" (:state e)))
        (is (= [{:tag "v0.1.0" :sha "1111111" :ref nil :resolved "v0.1.0" :state "behind"
                 :dep "io.github.jlt-commons/a" :path ["deps"] :file "deps.edn"}]
               (:pins e)))))
    (testing "a sha matching the latest tag's commit is current"
      (is (= "current" (:state (edge g "jlt-commons/b" "jlt-commons/c"))))
      (is (= "v0.3.0" (-> (edge g "jlt-commons/b" "jlt-commons/c") :pins first :resolved))))
    (testing "an alias pin counts, matched by symbol, and says where it sits"
      (is (= "current" (:state (edge g "jlt-commons/a" "jlt-commons/c"))))
      (is (= ["aliases" "test" "extra-deps"] (-> (edge g "jlt-commons/a" "jlt-commons/c") :pins first :path))))
    (testing "an untagged dependency pinned off its head is behind"
      (is (= "behind" (:state (edge g "jolt-lang/time" "jolt-lang/d")))))
    (is (= 4 (count (:edges g))) "maven, local and out-of-org coordinates are not edges")
    (is (nil? (edge g "jlt-commons/b" "jlt-commons/secret")))))

(def ^:private pin-a
  "{:deps {io.github.jlt-commons/a {:git/tag \"v0.1.0\" :git/sha \"1111111\"}}}")

(defn- graph-of [& nodes]
  (deps/build-graph (map #(deps/repo-row "jlt-commons" %) nodes) "2026-11-20T00:00:00Z"))

(deftest bb-edn-pins-are-edges-and-say-their-file
  (let [bb "{:deps {io.github.jlt-commons/a {:git/tag \"v0.2.0\" :git/sha \"3333333\"}} :tasks {t (shell \"x\")}}"
        g  (graph-of (repo "jlt-commons" "a" :deps "{}" :tags [["v0.2.0" (sha "3")]])
                     (repo "jlt-commons" "e" :deps "{:deps {}}" :bb bb))
        p  (first (:pins (edge g "jlt-commons/a" "jlt-commons/e")))]
    (is (some? p))
    (is (= "bb.edn" (:file p)))
    (is (= ["deps"] (:path p)))
    (is (= "current" (:state p)))))

(deftest the-same-pin-in-both-files-is-two-pins
  (let [g (graph-of (repo "jlt-commons" "a" :deps "{}" :tags [["v0.1.0" (sha "1")]])
                    (repo "jlt-commons" "e" :deps pin-a :bb pin-a))
        e (edge g "jlt-commons/a" "jlt-commons/e")]
    (is (= 1 (count (filter #(and (= "jlt-commons/a" (:from %)) (= "jlt-commons/e" (:to %))) (:edges g)))))
    (is (= 2 (count (:pins e))))
    (is (= #{"deps.edn" "bb.edn"} (set (map :file (:pins e)))))))

(deftest an-unparseable-bb-edn-warns-and-keeps-deps-edn-edges
  (let [err (java.io.StringWriter.)
        g   (binding [*err* err]
              (graph-of (repo "jlt-commons" "a" :deps "{}" :tags [["v0.1.0" (sha "1")]])
                        (repo "jlt-commons" "e" :deps pin-a :bb "{:deps")))
        out (str err)]
    (is (some? (edge g "jlt-commons/a" "jlt-commons/e")))
    (is (false? (:unreadable (lib g "jlt-commons/e"))))
    (is (true? (:bb_unreadable (lib g "jlt-commons/e"))))
    (is (false? (:bb_unreadable (lib g "jlt-commons/a"))))
    (is (str/includes? out "bb.edn does not parse"))))

(deftest an-unparseable-deps-edn-leaves-bb-edn-edges-and-flags-unreadable
  (let [g (graph-of (repo "jlt-commons" "a" :deps "{}" :tags [["v0.1.0" (sha "1")]])
                    (repo "jlt-commons" "e" :deps "{:deps" :bb pin-a))]
    (is (= ["bb.edn"] (map :file (:pins (edge g "jlt-commons/a" "jlt-commons/e")))))
    (is (true? (:unreadable (lib g "jlt-commons/e"))))))

(deftest a-sha-between-tags-is-judged-by-comparing-with-the-latest-tag
  (let [pin  (fn [s] (str "{:deps {io.github.o/a {:git/sha \"" s "\"}}}"))
        rows [(deps/repo-row "o" (repo "o" "a" :deps "{}" :tags [["v1.0.0" (sha "1")]]))
              (deps/repo-row "o" (repo "o" "ahead" :deps (pin (sha "7"))))
              (deps/repo-row "o" (repo "o" "old" :deps (pin (sha "6"))))
              (deps/repo-row "o" (repo "o" "lost" :deps (pin (sha "8"))))]
        asked (atom [])
        compare (fn [repo base head]
                  (swap! asked conj [repo base head])
                  ({(sha "7") "ahead" (sha "6") "behind"} head))
        g (deps/build-graph rows "t" {:compare compare})]
    (is (= "current" (:state (edge g "o/a" "o/ahead"))) "a commit after the latest tag contains it")
    (is (= "behind" (:state (edge g "o/a" "o/old"))))
    (is (= "unknown" (:state (edge g "o/a" "o/lost"))) "a failed comparison says nothing")
    (is (every? #(= ["o/a" "v1.0.0"] (subvec % 0 2)) @asked))
    (testing "without a compare fn the pin is unknown, not behind"
      (is (= "unknown" (:state (edge (deps/build-graph rows "t") "o/a" "o/ahead")))))))

(deftest unreadable-deps-edn-is-flagged-not-fatal
  (let [g (deps/build-graph [(deps/repo-row "o" (repo "o" "x" :deps "{:deps {"))] "t")]
    (is (true? (:unreadable (lib g "o/x"))))
    (is (empty? (:edges g)))))

(def chain
  "a <- b <- c, a <- c, a <- e, and d off on its own; x <-> y is a cycle."
  {:edges [{:from "a" :to "b"} {:from "b" :to "c"} {:from "a" :to "c"} {:from "a" :to "e"}
           {:from "x" :to "y"} {:from "y" :to "x"}]})

(deftest downstream-is-transitive
  (is (= #{"b" "c" "e"} (deps/downstream chain "a")))
  (is (= #{"c"} (deps/downstream chain "b")))
  (is (= #{} (deps/downstream chain "c")))
  (is (= #{"a" "b"} (deps/upstream chain "c"))))

(deftest update-waves-retag-each-library-after-everything-it-pins
  (testing "c pins both a and b, so it waits for b's new tag"
    (is (= {:waves [["b" "e"] ["c"]] :cycle []} (deps/update-plan chain "a"))))
  (is (= {:waves [["c"]] :cycle []} (deps/update-plan chain "b")))
  (is (= {:waves [] :cycle []} (deps/update-plan chain "c")))
  (testing "a cycle cannot be ordered and is reported instead of looping"
    (is (= {:waves [] :cycle ["x" "y"]} (deps/update-plan chain "x")))))

(deftest every-library-carries-its-plan-and-upstream
  (let [g (graph)
        a (lib g "jlt-commons/a")
        c (lib g "jlt-commons/c")]
    (is (= [["jlt-commons/b"] ["jlt-commons/c"]] (:waves a)))
    (is (= ["jlt-commons/a" "jlt-commons/b"] (:upstream c)))
    (is (= [] (:cycle a)))))

(defn- page [names cursor next]
  {:data {:organization {:repositories {:pageInfo {:hasNextPage (some? next) :endCursor next}
                                        :nodes (mapv #(repo "o" %) names)}}}})

(deftest fetch-pages-through-an-org-and-retries-a-bad-gateway
  (let [calls (atom [])
        fails (atom 1)
        post (fn [_path body]
               (swap! calls conj (get-in body [:variables :after]))
               (cond
                 (and (= 1 (count @calls)) (pos? @fails))
                 (do (swap! fails dec) (throw (ex-info "GitHub API 502" {:status 502})))
                 (nil? (get-in body [:variables :after])) (page ["a" "b"] nil "c1")
                 :else (page ["c"] "c1" nil)))
        rows (deps/fetch-org {:post-json post} "o" {:sleep (fn [_])})]
    (is (= ["a" "b" "c"] (map :name rows)))
    (is (= [nil nil "c1"] @calls))))

(deftest fetch-throws-on-graphql-errors
  (let [post (fn [_ _] {:errors [{:message "Could not resolve to an Organization"}]})
        e (try (deps/fetch-org {:post-json post} "nope" {:sleep (fn [_])}) nil
               (catch Exception e e))]
    (is (str/includes? (ex-message e) "Could not resolve"))))

;;; ------------------------------------------------- untagged, blocked_by, ready

(defn- rows [& nodes] (mapv #(deps/repo-row "o" %) nodes))

(defn- pin-of [lib-name tag sha-str]
  (str "{:deps {io.github.o/" lib-name " {:git/tag \"" tag "\" :git/sha \"" sha-str "\"}}}"))

(deftest an-accepted-untagged-library-is-not-behind
  (let [pinned (fn [s] (str "{:deps {io.github.o/u {:git/sha \"" s "\"}}}"))
        rs     (fn [s] (rows (repo "o" "u" :deps "{}")
                             (repo "o" "d" :deps (pinned s))))
        state  (fn [g] [(:state (edge g "o/u" "o/d")) (:state (first (:pins (edge g "o/u" "o/d"))))])]
    (is (= ["untagged" "untagged"] (state (deps/build-graph (rs (sha "6")) "t" {:untagged #{"o/u"}}))))
    (is (= ["behind" "behind"] (state (deps/build-graph (rs (sha "6")) "t"))))
    (is (= ["current" "current"] (state (deps/build-graph (rs (sha "f")) "t" {:untagged #{"o/u"}}))))
    (is (= ["current" "current"] (state (deps/build-graph (rs (sha "f")) "t"))))))

(deftest a-listed-library-that-has-a-tag-follows-the-normal-rules
  (let [g (deps/build-graph
           (rows (repo "o" "u" :deps "{}" :tags [["v1.0.0" (sha "1")]])
                 (repo "o" "d" :deps (pin-of "u" "v0.9.0" "0000000")))
           "t" {:untagged #{"o/u"}})]
    (is (= "unknown" (:state (edge g "o/u" "o/d"))) "a tag the library lacks is unknown")
    (let [g2 (deps/build-graph
              (rows (repo "o" "u" :deps "{}" :tags [["v1.0.0" (sha "1")] ["v0.9.0" (sha "0")]])
                    (repo "o" "d" :deps (pin-of "u" "v0.9.0" "0000000")))
              "t" {:untagged #{"o/u"}})]
      (is (= "behind" (:state (edge g2 "o/u" "o/d")))))))

(deftest untagged-ids-match-case-insensitively
  (let [g (deps/build-graph
           (rows (repo "o" "U" :deps "{}")
                 (repo "o" "d" :deps "{:deps {io.github.o/U {:git/sha \"6666666\"}}}"))
           "t" {:untagged #{"o/u"}})]
    (is (= "untagged" (:state (edge g "o/U" "o/d")))))
  (testing "a mixed-case id in fleet.json matches a lower-case repository"
    (let [g (deps/build-graph
             (rows (repo "o" "u" :deps "{}")
                   (repo "o" "d" :deps "{:deps {io.github.o/u {:git/sha \"6666666\"}}}"))
             "t" {:untagged #{"O/U"}})]
      (is (= "untagged" (:state (edge g "o/u" "o/d")))))))

(deftest worst-ranks-behind-current-untagged-unknown
  (let [pins   (fn [& dep-strs] (str "{:deps {" (str/join " " dep-strs) "}}"))
        g      (deps/build-graph
                (rows (repo "o" "u" :deps "{}")
                      (repo "o" "v" :deps "{}" :tags [["v1.0.0" (sha "1")]])
                      (repo "o" "d1" :deps (pins (str "io.github.o/u {:git/sha \"" (sha "6") "\"}")))
                      (repo "o" "d2" :deps (pins (str "io.github.o/u {:git/sha \"" (sha "6") "\"}")
                                                 (str "io.github.o/v {:git/ref \"main\"}"))))
                "t" {:untagged #{"o/u"}})]
    (is (= "untagged" (:state (edge g "o/u" "o/d1"))))
    (is (= "untagged" (:state (edge g "o/u" "o/d2"))))
    (is (= "unknown" (:state (edge g "o/v" "o/d2"))))
    (let [g2 (deps/build-graph
              (rows (repo "o" "u" :deps "{}")
                    (repo "o" "d" :deps (str "{:deps {io.github.o/u {:git/sha \"" (sha "6") "\"}}
                                               :aliases {:t {:extra-deps {io.github.o/u {:git/sha \"" (sha "f") "\"}}}}}")))
              "t" {:untagged #{"o/u"}})]
      (is (= "current" (:state (edge g2 "o/u" "o/d")))))
    (let [g3 (deps/build-graph
              (rows (repo "o" "u" :deps "{}")
                    (repo "o" "d" :deps (str "{:deps {io.github.o/u {:git/sha \"" (sha "6") "\"}}
                                               :aliases {:t {:extra-deps {io.github.o/u {:git/ref \"main\"}}}}}")))
              "t" {:untagged #{"o/u"}})]
      (is (= #{"untagged" "unknown"} (set (map :state (:pins (edge g3 "o/u" "o/d"))))))
      (is (= "untagged" (:state (edge g3 "o/u" "o/d")))))))

(defn- chain-rows
  "o/a <- o/b <- o/c, where b pins a's tag b-pin and c pins b's tag c-pin."
  [b-pin c-pin]
  (rows (repo "o" "a" :deps "{}" :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]])
        (repo "o" "b" :deps (pin-of "a" b-pin (if (= b-pin "v1.0.0") "1111111" "2222222"))
              :tags [["v2.0.0" (sha "b")] ["v1.0.0" (sha "a")]])
        (repo "o" "c" :deps (pin-of "b" c-pin (if (= c-pin "v1.0.0") "aaaaaaa" "bbbbbbb")))))

(deftest blocked-by-names-what-a-library-waits-on
  (let [g (deps/build-graph (chain-rows "v1.0.0" "v1.0.0") "t")]
    (is (= ["o/a"] (:blocked_by (lib g "o/b"))))
    (is (= ["o/b"] (:blocked_by (lib g "o/c"))))
    (is (= [] (:blocked_by (lib g "o/a"))))))

(deftest ready-edges-follow-the-spec-rule
  (let [g     (deps/build-graph (chain-rows "v1.0.0" "v1.0.0") "t")
        ready (:ready g)]
    (is (= [["o/a" "o/b"]] (map (juxt :from :to) ready)) "b -> c waits, because b is blocked")
    (is (= {:tag "v2.0.0" :sha (sha "2")} (:latest (first ready))))
    (is (= [{:dep "io.github.o/a" :state "behind" :tag "v1.0.0"}]
           (map #(select-keys % [:dep :state :tag]) (:pins (first ready))))))
  (testing "with b's pin moved to a's latest, a -> b is not behind and b -> c is ready"
    (let [g (deps/build-graph (chain-rows "v2.0.0" "v1.0.0") "t")]
      (is (= [["o/b" "o/c"]] (map (juxt :from :to) (:ready g))))
      (is (= [] (:blocked_by (lib g "o/b")))))))

(deftest ready-lists-only-the-behind-pins
  (let [dep (fn [t s] (str "io.github.o/a {:git/tag \"" t "\" :git/sha \"" s "\"}"))
        g   (deps/build-graph
             (rows (repo "o" "a" :deps "{}" :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]])
                   (repo "o" "d" :deps (str "{:deps {" (dep "v1.0.0" "1111111") "}
                                             :aliases {:t {:extra-deps {" (dep "v2.0.0" "2222222") "}}}}")))
             "t")
        pins (:pins (first (:ready g)))]
    (is (= 2 (count (:pins (edge g "o/a" "o/d")))))
    (is (= ["v1.0.0"] (map :tag pins)))))

(deftest no-ready-edge-from-an-untagged-or-unreadable-library
  (testing "untagged library, behind pin"
    (let [g (deps/build-graph
             (rows (repo "o" "u" :deps "{}")
                   (repo "o" "d" :deps (str "{:deps {io.github.o/u {:git/sha \"" (sha "6") "\"}}}")))
             "t")]
      (is (= "behind" (:state (edge g "o/u" "o/d"))))
      (is (= [] (:ready g)))))
  (testing "library whose deps.edn does not parse"
    (let [g (deps/build-graph
             (rows (repo "o" "bad" :deps "{:deps {" :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]])
                   (repo "o" "d" :deps (pin-of "bad" "v1.0.0" "1111111")))
             "t")]
      (is (true? (:unreadable (lib g "o/bad"))))
      (is (= "behind" (:state (edge g "o/bad" "o/d"))))
      (is (= [] (:ready g))))))

(deftest a-cycle-has-no-ready-edge
  (let [g (deps/build-graph
           (rows (repo "o" "x" :deps (pin-of "y" "v1.0.0" "1111111")
                       :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]])
                 (repo "o" "y" :deps (pin-of "x" "v1.0.0" "1111111")
                       :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]]))
           "t")]
    (is (= "behind" (:state (edge g "o/x" "o/y"))))
    (is (= "behind" (:state (edge g "o/y" "o/x"))))
    (is (= [] (:ready g)))))

(deftest a-one-sided-cycle-has-no-ready-edge
  (let [g (deps/build-graph
           (rows (repo "o" "x" :deps (pin-of "y" "v2.0.0" "2222222")
                       :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]])
                 (repo "o" "y" :deps (pin-of "x" "v1.0.0" "1111111")
                       :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]]))
           "t")]
    (is (= ["o/x" "o/y"] (:cycle (lib g "o/x"))))
    (is (= ["o/x" "o/y"] (:cycle (lib g "o/y"))))
    (is (= "behind" (:state (edge g "o/x" "o/y"))))
    (is (= [] (:ready g)))))

(deftest no-ready-edge-from-a-library-whose-bb-edn-does-not-parse
  (let [g (binding [*err* (java.io.StringWriter.)]
            (deps/build-graph
             (rows (repo "o" "a" :deps "{}" :bb "{:deps"
                         :tags [["v2.0.0" (sha "2")] ["v1.0.0" (sha "1")]])
                   (repo "o" "d" :deps (pin-of "a" "v1.0.0" "1111111")))
             "t"))]
    (is (true? (:bb_unreadable (lib g "o/a"))))
    (is (= "behind" (:state (edge g "o/a" "o/d"))))
    (is (= [] (:ready g)))))

(deftest ready-is-in-the-graph
  (let [g (deps/build-graph (chain-rows "v1.0.0" "v1.0.0") "t")]
    (is (seq (:ready g)))
    (is (= (:ready g) (deps/ready-edges (:libraries g) (:edges g))))
    (is (= [:schema :generated_at :orgs :libraries :edges :ready] (keys g)))))
