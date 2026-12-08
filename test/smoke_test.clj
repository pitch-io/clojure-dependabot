(ns smoke-test
  (:require
    [camel-snake-kebab.core :as csk]
    [cheshire.core :as json]
    [babashka.fs :as fs]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [clojure-dependabot :refer [main list-outdated severities-above keys-eq-not-nil antq-dependency-matches
                                antq-dependency-should-keep antq-dependency-matches parse-ignore-dependencies slugify]]))

(defn- bail [& args]
  (throw (ex-info "Called a banned function" {:args args})))

(defn- get-resource [file]
  (-> (str "resources/" file)
      io/resource
      slurp))

(defn- json-resource [file]
  (-> (get-resource file)
      (json/parse-string csk/->kebab-case-keyword)))

(def default-opts
  {:github-workspace "/dev/null"
   :github-step-summary "/dev/null"})

(defn- noop [& args])

(defmacro ^:private with-temp-dir
  "Binds `sym` to the path of a new temporary directory, which is deleted after `body` runs."
  [[sym] & body]
  `(let [~sym (str (fs/create-temp-dir))]
     (try
       ~@body
       (finally
         (fs/delete-tree ~sym)))))

(defmacro ^:private with-out-str-value
  "Evaluates `body` with its output discarded, and returns its value."
  [& body]
  `(let [v# (atom nil)]
     (with-out-str (reset! v# (do ~@body)))
     @v#))

;; strings owned by the code under test, so the tests don't hard-code them
(def ^:private commit-message #'clojure-dependabot/commit-message)
(def ^:private pr-title #'clojure-dependabot/pr-title)
(def ^:private pr-branch #'clojure-dependabot/pr-branch)
(def ^:private branch (pr-branch "deps.edn"))

(defn- warned-about?
  "Whether `out` contains a GitHub Actions warning annotation mentioning `file`."
  [out file]
  (boolean (some #(and (str/starts-with? % "::warning::") (str/includes? % file))
                 (str/split-lines out))))

(defn- mock-git-ls-files [dir]
  (seq ["deps.edn" "foo/project.clj"]))

(defn- mock-outdated-cmd
  "Like antq, names each report's file by the directory it was given joined with the file name."
  [dir]
  {:out (->> (json/parse-string (get-resource "outdated.json") true)
             (map #(update % :file (fn [file] (str (fs/path dir file)))))
             json/generate-string)})

(defn mock-gh-api-dependabot-alerts [& opts]
  (get-resource "dependabot-alerts.json"))

(defn- mock-mvn-tree-txt [dir temp-file]
  (str "foo:foo:jar:0.1.0\n"
       "+- com.cognitect.aws:ssm:jar:871.2.34.6:compile\n"
       "|  +- commons-codec:commons-codec:jar:1.17.1:compile\n"
       "|  +- org.bouncycastle:bcpkix-jdk18on:jar:1.78.1:compile\n"
       "|  |  \\- org.bouncycastle:bcutil-jdk18on:jar:1.78.1:compile\n"))

(defn- mock-mvn-tree-json [dir temp-file]
  (get-resource "maven-dependencies.json"))

(deftest test-list-outdated
  (testing "listing outdated files produces a nice hashmap"
    (with-redefs [babashka.process/sh bail
                  clojure-dependabot/outdated-cmd mock-outdated-cmd]
      (let [file {:full-path "/dev/null/deps.edn"
                   :project-path "deps.edn"}
            parsed (list-outdated [file] {})]
        (is (some? parsed))
        (is (not-empty (->> parsed keys (filter some?))))
        (is (not-empty (->> parsed (map second) (filter some?) (filter not-empty))))
        (is (not-empty (get parsed (:project-path file))))))))

(deftest test-list-outdated-only-reports-the-project-file
  (testing "antq's reports on other files in the project's directory aren't listed for the project"
    (let [report (fn [name file] {:name name :file file :version "1" :latest-version "2"})
          deps-edn {:full-path "/ws/foo/deps.edn" :project-path "foo/deps.edn"}
          project-clj {:full-path "/ws/foo/project.clj" :project-path "foo/project.clj"}]
      (with-redefs [babashka.process/sh bail
                    clojure-dependabot/outdated-cmd
                    (fn [dir]
                      (is (= "/ws/foo" dir))
                      {:out (json/generate-string
                              [(report "a/deps" "/ws/foo/deps.edn")
                               (report "b/lein" "/ws/foo/project.clj")
                               (report "c/shadow" "/ws/foo/shadow-cljs.edn")
                               (report "actions/checkout" "/ws/foo/.github/workflows/ci.yml")
                               (report "d/local-root" "/ws/bar/deps.edn")])})]
        (is (= {"foo/deps.edn" #{"a/deps"} "foo/project.clj" #{"b/lein"}}
               (update-vals (list-outdated [deps-edn project-clj] {}) #(set (map :name %)))))))))

(deftest test-list-outdated-runs-antq-once-per-directory
  (testing "antq reports on every project file in a directory, so it's run once for all of them"
    (let [report (fn [name file] {:name name :file file :version "1" :latest-version "2"})
          dirs (atom [])
          files [{:full-path "/ws/foo/deps.edn" :project-path "foo/deps.edn"}
                 {:full-path "/ws/foo/bb.edn" :project-path "foo/bb.edn"}
                 {:full-path "/ws/foo/project.clj" :project-path "foo/project.clj"}
                 {:full-path "/ws/bar/bb.edn" :project-path "bar/bb.edn"}]]
      (with-redefs [babashka.process/sh bail
                    clojure-dependabot/outdated-cmd
                    (fn [dir]
                      (swap! dirs conj dir)
                      {:out (json/generate-string
                              [(report (str dir "/deps") (str dir "/deps.edn"))
                               (report (str dir "/bb") (str dir "/bb.edn"))])})]
        (is (= {"foo/deps.edn" #{"/ws/foo/deps"}
                "foo/bb.edn" #{"/ws/foo/bb"}
                "bar/bb.edn" #{"/ws/bar/bb"}}
               (update-vals (with-out-str-value (list-outdated files {})) #(set (map :name %)))))
        (is (= ["/ws/foo" "/ws/bar"] @dirs))))))

(deftest test-list-outdated-skips-bb-edn-antq-cant-read
  (testing "antq fails on a bb.edn that isn't EDN, so it's skipped and the other projects are still listed"
    (with-temp-dir [dir]
      (spit (str (fs/path dir "bb.edn")) "{:deps {b/b {:mvn/version \"1\"}} :tasks {t (run! #(prn %) [])}}")
      (let [calls (atom [])
            out (with-out-str
                  (with-redefs [babashka.process/sh bail
                                clojure-dependabot/outdated-cmd
                                (fn [dir & args]
                                  (swap! calls conj (vec args))
                                  {:out (json/generate-string
                                          [{:name "a/a" :file (str dir "/deps.edn") :version "1" :latest-version "2"}])})]
                    (is (= {"deps.edn" #{"a/a"}}
                           (update-vals (list-outdated [{:full-path (str (fs/path dir "deps.edn")) :project-path "deps.edn"}
                                                        {:full-path (str (fs/path dir "bb.edn")) :project-path "bb.edn"}]
                                                       {})
                                        #(set (map :name %)))))))]
        (is (= [["--skip=babashka"]] @calls))
        (is (warned-about? out "bb.edn"))))
    (testing "a bb.edn that is EDN isn't skipped"
      (with-temp-dir [dir]
        (spit (str (fs/path dir "bb.edn")) "{:deps {b/b {:mvn/version \"1\"}}}")
        (let [calls (atom [])]
          (with-redefs [babashka.process/sh bail
                        clojure-dependabot/outdated-cmd (fn [_dir & args] (swap! calls conj (vec args)) {:out "[]"})]
            (with-out-str (list-outdated [{:full-path (str (fs/path dir "bb.edn")) :project-path "bb.edn"}] {})))
          (is (= [[]] @calls)))))))

(deftest test-list-outdated-leaves-out-up-to-date-projects
  (let [deps-edn {:full-path "/ws/foo/deps.edn" :project-path "foo/deps.edn"}
        project-clj {:full-path "/ws/foo/project.clj" :project-path "foo/project.clj"}]
    (with-redefs [babashka.process/sh bail
                  clojure-dependabot/outdated-cmd
                  (fn [_] {:out (json/generate-string
                                  [{:name "a/deps" :file "/ws/foo/deps.edn" :version "1" :latest-version "2"}
                                   {:name "b/ignored" :file "/ws/foo/project.clj" :version "1" :latest-version "2"}])})]
      (is (= ["foo/deps.edn"]
             (keys (list-outdated [deps-edn project-clj]
                                  {:ignore-dependencies [{:group-id "b" :artifact-id "ignored"}]})))
          "a project whose only outdated dependency is ignored is left out")
      (is (= {} (list-outdated [project-clj] {:ignore-dependencies [{:group-id "b" :artifact-id "ignored"}]}))))))

(deftest severity-filtering
  (is (= (severities-above "critical") (seq ["critical"])))
  (is (= (severities-above "high") (seq ["critical" "high"])))
  (is (= (severities-above nil) (seq ["critical" "high" "medium" "low"]))))

(deftest test-slugify
  (is (= (slugify "test") "test"))
  (is (= (slugify "one two") "one-two"))
  (is (= (slugify " WAT lol / okay??? ") "wat-lol-okay")))

(deftest test-keys-eq-not-nil
  (is (not (keys-eq-not-nil :foo {} {})))
  (is (not (keys-eq-not-nil :foo {:foo :bar} {})))
  (is (not (keys-eq-not-nil :foo {:foo :bar} {:foo :baz})))
  (is (not (keys-eq-not-nil :foo {:foo :bar} {:foo :baz})))
  (is (keys-eq-not-nil :foo {:foo :bar} {:foo :bar})))

(deftest test-antq-dependency-matches
  (testing "identical"
    (is (antq-dependency-matches
          {:group-id "foo" :artifact-id "bar"}
          {:group-id "foo" :artifact-id "bar"})))
  (testing "identical, with version"
    (is (antq-dependency-matches
          {:group-id "foo" :artifact-id "bar" :version "1.2.3"}
          {:group-id "foo" :artifact-id "bar" :version "1.2.3"})))
  (testing "wildcard version match"
    (is (antq-dependency-matches
          {:group-id "foo" :artifact-id "bar" :version "1.2.3"}
          {:group-id "foo" :artifact-id "bar"})))
  (testing "no match"
    (is (not (antq-dependency-matches
               {:group-id "foo" :artifact-id "bar"}
               {:group-id "baz" :artifact-id "quux"}))))
  (testing "wrong version"
    (is (not (antq-dependency-matches
               {:group-id "foo" :artifact-id "bar" :version "1.2.3"}
               {:group-id "foo" :artifact-id "bar" :version "4.5.6"})))))

(deftest test-antq-dependency-should-keep
  (testing "nothing in the ignore rules"
    (is (antq-dependency-should-keep
          {:name "foo/bar" :version "1.2.3"}
          nil))
    (is (antq-dependency-should-keep
          {:name "foo/bar" :version "1.2.3"}
          [])))
  (testing "non-matching ignore rule"
    (is (antq-dependency-should-keep
          {:name "foo/bar" :version "1.2.3"}
          [{:group-id "baz" :artifact-id "quux"}])))
  (testing "matching ignore rule, no version"
    (is (not (antq-dependency-should-keep
               {:name "foo/bar" :version "1.2.3"}
               [{:group-id "foo" :artifact-id "bar"}]))))
  (testing "matching ignore rule, with version"
    (is (not (antq-dependency-should-keep
               {:name "foo/bar" :version "1.2.3"}
               [{:group-id "foo" :artifact-id "bar" :version "1.2.3"}]))))
  (testing "matching ignore rule, wrong version"
    (is (antq-dependency-should-keep
           {:name "foo/bar" :version "1.2.3"}
           [{:group-id "foo" :artifact-id "bar" :version "4.5.6"}]))))

(defn- workspace-changes
  "A stub for `workspace-changed?`: the workspace is clean when PRs start being managed, and then
  whether it has changed after each project's updates, in turn."
  [& changed]
  (let [answers (atom (cons false changed))]
    (fn [_workspace]
      (let [answer (first @answers)]
        (swap! answers rest)
        answer))))

(deftest test-manage-prs-requires-clean-workspace
  (testing "PRs aren't managed when tracked files have already changed, as they'd be committed to the PRs"
    (let [calls (atom [])]
      (with-redefs [babashka.process/sh bail
                    clojure-dependabot/git (fn [_dir & args] (swap! calls conj (vec args)) {:out " M src/core.clj\n"})
                    clojure-dependabot/list-prs (fn [& _] (swap! calls conj :list-prs) "[]")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not managing PRs"
                              (with-out-str
                                (#'clojure-dependabot/manage-prs [] {} [{:full-path "/ws/deps.edn" :project-path "deps.edn"}]
                                                                 {:github-workspace "/ws"})))))
      (is (not-any? #{:list-prs} @calls) "nothing is done"))))

(deftest test-manage-prs-runs-antq-updates
  (testing "each update is run with antq in the project's directory, not on the project file"
    (with-temp-dir [workspace]
      (let [project-dir (str (fs/create-dirs (fs/path workspace "foo")))
            file {:full-path (str (fs/path project-dir "deps.edn"))
                  :project-path "foo/deps.edn"}
            alerts [{:dependency {:manifest-path "foo/deps.edn" :package {:name "foo:bar"}}}]
            outdated {"foo/deps.edn" #{{:name "baz/quux" :latest-version "1.0.0"}}}
            calls (atom [])]
        (with-redefs [babashka.process/sh bail
                      clojure-dependabot/list-prs (constantly "[]")
                      clojure-dependabot/antq-update (fn [& args] (swap! calls conj (vec args)))
                      clojure-dependabot/workspace-changed? (workspace-changes false)]
          (#'clojure-dependabot/manage-prs alerts outdated [file] {:security-updates-only false}))
        (let [skip (#'clojure-dependabot/antq-skip (:full-path file))]
          (is (= [[project-dir "foo/bar" nil skip]
                  [project-dir "baz/quux" "1.0.0" skip]]
                 @calls)))))))

(deftest test-antq-cmd
  (testing "antq is pointed at the project, but run from an empty directory so the project's deps.edn isn't merged in"
    (with-temp-dir [project-dir]
      (let [[opts & cmd] (#'clojure-dependabot/antq-cmd project-dir "--upgrade")
            working-dir (:dir opts)]
        (is (not= project-dir working-dir))
        (is (fs/directory? working-dir))
        (is (empty? (fs/list-dir working-dir)) "antq also scans its working directory, which must have no project files")
        (is (= ["clojure" "-Sdeps" @#'clojure-dependabot/deps-edn "-M" "-m" "antq.core"] (take 6 cmd)))
        (is (= ["--directory" project-dir "--upgrade"] (drop 6 cmd)))))))

(deftest test-manage-prs-continues-after-failed-antq-update
  (testing "an update antq can't make is warned about, and the other updates and the PR still happen"
    (with-temp-dir [workspace]
      (let [project-dir (str (fs/create-dirs (fs/path workspace "foo")))
            file {:full-path (str (fs/path project-dir "deps.edn"))
                  :project-path "foo/deps.edn"}
            alerts [{:dependency {:manifest-path "foo/deps.edn" :package {:name "foo:bar"}}}]
            outdated {"foo/deps.edn" #{{:name "baz/quux" :latest-version "1.0.0"}}}
            calls (atom [])
            out (with-out-str
                  (with-redefs [babashka.process/sh bail
                                clojure-dependabot/list-prs (constantly "[]")
                                clojure-dependabot/antq-update (fn [_dir package & _]
                                                                 (swap! calls conj [:update package])
                                                                 (when (= "foo/bar" package)
                                                                   (throw (ex-info "Process erred" {:err "upgrade failed"}))))
                                clojure-dependabot/vuln-summary (constantly "body")
                                clojure-dependabot/workspace-changed? (workspace-changes true)
                                clojure-dependabot/open-pr (fn [{:keys [file]}] (swap! calls conj [:open file]))]
                    (#'clojure-dependabot/manage-prs alerts outdated [file] {:security-updates-only false})))]
        (is (= [[:update "foo/bar"] [:update "baz/quux"] [:open "foo/deps.edn"]] @calls))
        (is (warned-about? out "foo/deps.edn"))
        (is (str/includes? out "upgrade failed") "antq's error output is logged")))))

(deftest test-gh-package->antq-name
  (let [gh-package->antq-name #'clojure-dependabot/gh-package->antq-name]
    (is (= "com.fasterxml.jackson.core/jackson-databind"
           (gh-package->antq-name "com.fasterxml.jackson.core:jackson-databind")))
    (is (= "foo/bar" (gh-package->antq-name "foo/bar")) "antq-style names are unchanged")))

(deftest test-antq-skip
  (let [antq-skip #'clojure-dependabot/antq-skip]
    (testing "every other project type is skipped, so only the project file and its pom.xml are updated"
      (is (= ["babashka" "boot" "circle-ci" "github-action" "gradle" "leiningen" "shadow-cljs"]
             (antq-skip "/ws/foo/deps.edn")))
      (is (= ["babashka" "boot" "circle-ci" "clojure-cli" "github-action" "gradle" "shadow-cljs"]
             (antq-skip "/ws/foo/project.clj"))))
    (testing "a bb.edn's PR doesn't update a pom.xml, which belongs to another project in its directory"
      (is (= ["boot" "circle-ci" "clojure-cli" "github-action" "gradle" "leiningen" "pom" "shadow-cljs"]
             (antq-skip "/ws/foo/bb.edn"))))))

(deftest test-antq-update
  (testing "each skipped project type is its own --skip option, as antq rejects `--skip=a:b`"
    (with-temp-dir [project-dir]
      (let [calls (atom [])]
        (with-redefs [clojure-dependabot/sh (fn [& args] (swap! calls conj (vec args)) {:out ""})]
          (#'clojure-dependabot/antq-update project-dir "foo/bar" "1.0.0" ["boot" "gradle"]))
        (is (= [["--directory" project-dir "--upgrade" "--force" "--focus=foo/bar@1.0.0" "--skip=boot" "--skip=gradle"]]
               (map #(drop 7 %) @calls)))))))

(deftest test-antq-updates
  (let [antq-updates #'clojure-dependabot/antq-updates
        file {:full-path "/ws/deps.edn" :project-path "deps.edn"}
        alert (fn [manifest-path package]
                {:dependency {:manifest-path manifest-path :package {:name package}}
                 :security-advisory {:vulnerabilities [{:package {:name package}}
                                                       {:package {:name "not:in-this-project"}}]}})
        outdated {"deps.edn" #{{:name "baz/quux" :version "0.9.0" :latest-version "1.0.0"}}
                  "other/deps.edn" #{{:name "other/thing" :version "1" :latest-version "2"}}}]
    (testing "security updates come first, in antq's group/artifact form, followed by outdated dependencies"
      (is (= [["foo/bar" nil] ["baz/quux" "1.0.0"]]
             (antq-updates file [(alert "deps.edn" "foo:bar")] outdated false))))

    (testing "only security updates when security-updates-only"
      (is (= [["foo/bar" nil]]
             (antq-updates file [(alert "deps.edn" "foo:bar")] outdated true))))

    (testing "security updates target each alert's own package, once, not every package in the advisory"
      (is (= [["foo/bar" nil]]
             (antq-updates file
                           [(alert "deps.edn" "foo:bar")
                            ;; a second alert for the same package, e.g. from a different advisory
                            (alert "deps.edn" "foo:bar")
                            ;; an alert for a different project
                            (alert "other/deps.edn" "baz:quux")]
                           outdated
                           true))))

    (testing "nothing to update"
      (is (empty? (antq-updates file [] {} false))))))

(deftest test-alert-for-project?
  (let [alert-for-project? #'clojure-dependabot/alert-for-project?
        alert (fn [manifest-path] {:dependency {:manifest-path manifest-path}})
        project (fn [project-path] {:project-path project-path})]
    (testing "alerts are reported against the project file submitted as the manifest"
      (is (alert-for-project? (project "foo/deps.edn") (alert "foo/deps.edn")))
      (is (alert-for-project? (project "deps.edn") (alert "deps.edn")) "a project at the repository root"))
    (testing "alerts for other projects are not matched"
      (is (not (alert-for-project? (project "foo/deps.edn") (alert "foo/project.clj"))) "the other project in the same directory")
      (is (not (alert-for-project? (project "foo/deps.edn") (alert "foo/pom.xml"))) "the generated pom.xml")
      (is (not (alert-for-project? (project "deps.edn") (alert "foo/deps.edn")))))))

(deftest test-pr-action
  (let [pr-action #'clojure-dependabot/pr-action]
    (doseq [[open-pr? changed? expected] [[false true :open]
                                          [true true :update]
                                          [true false :close]
                                          [false false :none]]]
      (is (= expected (pr-action {:open-pr? open-pr? :changed? changed?}))
          (str "open PR: " open-pr? ", changed: " changed?)))))

(deftest test-branch-plan
  (let [branch-plan #'clojure-dependabot/branch-plan]
    (doseq [[remote-branch? bot-tip? expected] [[false nil :create]
                                                [true true :overwrite]
                                                [true false :skip]]]
      (is (= expected (branch-plan {:remote-branch? remote-branch? :bot-tip? bot-tip?}))
          (str "remote branch: " remote-branch? ", bot tip: " bot-tip?)))))

(deftest test-gh-pr-create-args
  (let [gh-pr-create-args #'clojure-dependabot/gh-pr-create-args
        opts {:file "deps.edn" :body "body" :base-branch "main"}
        base ["pr" "create" "--base" "main" "--title" (pr-title "deps.edn") "--body" "body"]]
    (is (= base (gh-pr-create-args opts)))
    (is (= base (gh-pr-create-args (assoc opts :reviewers [] :labels []))) "empty lists are left out")
    (is (= (into base ["--reviewer" "alice,bob" "--label" "deps,security"])
           (gh-pr-create-args (assoc opts :reviewers ["alice" "bob"] :labels ["deps" "security"]))))))

(deftest test-manage-prs-handles-each-project-once
  (testing "PRs are managed once per project, regardless of how many alerts it has (including none)"
    (with-temp-dir [workspace]
      (let [many-alerts {:full-path (str (fs/path workspace "a" "deps.edn"))
                         :project-path "a/deps.edn"}
            no-alerts {:full-path (str (fs/path workspace "b" "deps.edn"))
                       :project-path "b/deps.edn"}
            alerts [{:dependency {:manifest-path "a/deps.edn" :package {:name "foo:bar"}}}
                    {:dependency {:manifest-path "a/deps.edn" :package {:name "baz:quux"}}}]
            calls (atom [])]
        (with-redefs [babashka.process/sh bail
                      clojure-dependabot/list-prs (constantly (json/generate-string [{:number 7 :headRefName (pr-branch "b/deps.edn")}]))
                      clojure-dependabot/antq-update (constantly nil)
                      clojure-dependabot/vuln-summary (constantly "body")
                      clojure-dependabot/workspace-changed? (workspace-changes true false)
                      clojure-dependabot/open-pr (fn [{:keys [file]}] (swap! calls conj [:open file]))
                      clojure-dependabot/close-pr (fn [number _opts] (swap! calls conj [:close number]))]
          (#'clojure-dependabot/manage-prs alerts {} [many-alerts no-alerts] {:security-updates-only true}))
        (is (= [[:open "a/deps.edn"] [:close 7]] @calls))))))

(def ^:private pr-opts
  {:file "deps.edn"
   :branch branch
   :body "body"
   :base-branch "main"
   :github-ref "refs/heads/main"
   :github-repository "owner/repo"
   :github-workspace "/workspace"})

(defn- git! [dir & args]
  (let [{:keys [exit out err]} (apply babashka.process/sh {:dir (str dir)} "git" args)]
    (when-not (zero? exit)
      (throw (ex-info "git failed" {:args args :out out :err err})))
    (str/trim out)))

(defn- init-repo-with-pr-branch
  "Sets up a bare `origin`, plus a clone on `main` with an uncommitted update to deps.edn,
  and an existing PR branch on origin with a different version of deps.edn."
  [root]
  (let [origin (fs/path root "origin.git")
        work (fs/path root "work")]
    (git! root "init" "-q" "--bare" "-b" "main" (str origin))
    (git! root "clone" "-q" (str origin) (str work))
    (doseq [[k v] {"user.name" "test" "user.email" "test@example.com" "commit.gpgsign" "false"}]
      (git! work "config" k v))
    (git! work "switch" "-q" "-c" "main")
    (spit (str (fs/path work "deps.edn")) "{:deps {foo/bar {:mvn/version \"1\"}}}\n")
    (git! work "add" "deps.edn")
    (git! work "commit" "-q" "-m" "base")
    (git! work "push" "-q" "origin" "main")
    (git! work "switch" "-q" "-c" branch)
    (spit (str (fs/path work "deps.edn")) "{:deps {foo/bar {:mvn/version \"2\"}}}\n")
    (git! work "commit" "-q" "-am" (commit-message "deps.edn"))
    (git! work "push" "-q" "origin" branch)
    (git! work "switch" "-q" "main")
    (git! work "branch" "-q" "-D" branch)
    (spit (str (fs/path work "deps.edn")) "{:deps {foo/bar {:mvn/version \"3\"}}}\n")
    {:origin origin :work work}))

(defn- push-foreign-commit!
  "Has someone other than the bot push a commit to the PR branch on `origin`, from a separate
  clone under `root`. Returns the new tip of the branch."
  [root origin]
  (let [other (fs/path root "other")]
    (git! root "clone" "-q" "-b" branch (str origin) (str other))
    (spit (str (fs/path other "deps.edn")) "{:deps {foo/bar {:mvn/version \"2\"}} :paths [\"src\"]}\n")
    (git! other "-c" "user.name=human" "-c" "user.email=human@example.com" "-c" "commit.gpgsign=false"
          "commit" "-q" "-am" "manual fix")
    (git! other "push" "-q" "origin" branch)
    (git! other "rev-parse" "HEAD")))

(defn- remote-pr-head [origin]
  (git! origin "rev-parse" (str "refs/heads/" branch)))

(def ^:private fake-clock
  "Seconds since the epoch, advanced for every git call made by the code under test."
  (atom 1700000000))

(defn- with-fake-git-date
  "Adds a fake, always-increasing commit date to the options of a git call, so that rebuilding a
  commit always gives it a new hash, even within the same second. Otherwise an unnecessary
  force-push of an identical commit would be invisible on origin."
  [opts]
  (let [date (str (swap! fake-clock inc) " +0000")]
    (update opts :extra-env merge {"GIT_AUTHOR_DATE" date "GIT_COMMITTER_DATE" date})))

(defn- run-with-stubbed-gh!
  "Calls `(pr-fn opts)` against the real git repo `work`, with `gh` stubbed.
  `comments` are the PR's existing comment bodies. Returns the `gh` calls made and the output logged."
  [pr-fn work & {:keys [comments]}]
  (let [real-sh @#'clojure-dependabot/sh
        gh-calls (atom [])
        out (with-out-str
              (with-redefs [clojure-dependabot/gh (fn [dir & args]
                                                    (is (= (str work) dir) "gh runs in the workspace")
                                                    (swap! gh-calls conj (into ["gh"] args))
                                                    {:out (json/generate-string [(map (fn [b] {:body b}) comments)])})
                            clojure-dependabot/sh (fn [& args]
                                                    (cond
                                                      (and (map? (first args)) (= "git" (second args)))
                                                      (apply real-sh (with-fake-git-date (first args)) (rest args))

                                                      :else
                                                      (apply real-sh args)))]
                (pr-fn (assoc pr-opts :github-workspace (str work)))))]
    {:gh-calls @gh-calls :out out}))

(defn- update-pr! [work & opts]
  (apply run-with-stubbed-gh! #(#'clojure-dependabot/update-pr 7 %) work opts))

(defn- open-pr! [work & opts]
  (apply run-with-stubbed-gh! #'clojure-dependabot/open-pr work opts))

(deftest test-update-pr
  (with-temp-dir [root]
    (let [{:keys [origin work]} (init-repo-with-pr-branch root)]
      (testing "an existing PR branch is updated even though it has its own version of the file"
        (let [{:keys [gh-calls]} (update-pr! work)]
          (is (= "{:deps {foo/bar {:mvn/version \"3\"}}}"
                 (git! origin "show" (str branch ":deps.edn"))))
          (is (= (git! origin "rev-parse" "main") (git! origin "rev-parse" (str branch "~1")))
              "the PR branch is rebuilt on top of the base branch")
          (is (= "main" (git! work "branch" "--show-current")) "the base branch is checked out afterwards")
          (is (= "" (git! work "status" "--porcelain")) "the working tree is left clean")
          (is (= [["gh" "pr" "edit" 7]] (map #(subvec % 0 4) gh-calls)) "the PR is edited by number")))

      (testing "re-running with the same update does not push a new commit"
        (let [head-before (remote-pr-head origin)]
          (spit (str (fs/path work "deps.edn")) "{:deps {foo/bar {:mvn/version \"3\"}}}\n")
          (let [{:keys [gh-calls]} (update-pr! work)]
            (is (= head-before (remote-pr-head origin)))
            (is (= [["gh" "pr" "edit" 7]] (map #(subvec % 0 4) gh-calls)) "the PR description is still refreshed")))))))

(deftest test-update-pr-skips-branches-with-other-commits
  (with-temp-dir [root]
    (let [{:keys [origin work]} (init-repo-with-pr-branch root)
          marker @#'clojure-dependabot/skipped-pr-comment-marker
          human-head (push-foreign-commit! root origin)]
      (testing "the update is skipped and the PR is told why"
        (let [{:keys [gh-calls]} (update-pr! work)]
          (is (= human-head (remote-pr-head origin)) "the other commit is not overwritten")
          (is (= "main" (git! work "branch" "--show-current")))
          (is (= "" (git! work "status" "--porcelain")) "the skipped update is discarded")
          (is (= ["gh" "api" "repos/owner/repo/issues/7/comments"] (subvec (first gh-calls) 0 3)))
          (is (= ["gh" "pr" "comment" 7 "--body"] (subvec (second gh-calls) 0 5)))
          (is (str/starts-with? (nth (second gh-calls) 5) marker))
          (is (= 2 (count gh-calls)) "the PR description is not edited")))

      (testing "the comment is only posted the first time"
        (spit (str (fs/path work "deps.edn")) "{:deps {foo/bar {:mvn/version \"3\"}}}\n")
        (let [{:keys [gh-calls]} (update-pr! work :comments ["unrelated" (str marker "\nalready posted")])]
          (is (= human-head (remote-pr-head origin)))
          (is (= [["gh" "api"]] (map #(subvec % 0 2) gh-calls)) "no new comment is posted"))))))

(deftest test-open-pr-over-leftover-bot-branch
  (testing "a leftover branch whose tip is the bot's commit (e.g. from a closed PR) is force-pushed over"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            {:keys [gh-calls out]} (open-pr! work)]
        (is (= "{:deps {foo/bar {:mvn/version \"3\"}}}"
               (git! origin "show" (str branch ":deps.edn"))))
        (is (= (git! origin "rev-parse" "main") (git! origin "rev-parse" (str branch "~1")))
            "the branch is rebuilt on top of the base branch")
        (is (= "main" (git! work "branch" "--show-current")))
        (is (= "" (git! work "status" "--porcelain")))
        (is (= [["gh" "pr" "create"]] (map #(subvec % 0 3) gh-calls)))
        (is (not (str/includes? out "::warning::")))))))

(deftest test-open-pr-skips-leftover-branch-with-other-commits
  (testing "a leftover branch with someone else's commit is not overwritten, and a warning is emitted"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            human-head (push-foreign-commit! root origin)
            {:keys [gh-calls out]} (open-pr! work)]
        (is (= human-head (remote-pr-head origin)) "the other commit is not overwritten")
        (is (= [] gh-calls) "no PR is opened")
        (is (warned-about? out "deps.edn"))
        (is (= "main" (git! work "branch" "--show-current")))
        (is (= "" (git! work "status" "--porcelain")) "the skipped update is discarded")))))

(defn- delete-remote-pr-branch! [origin]
  (git! origin "branch" "-q" "-D" branch))

(deftest test-open-pr-new-branch
  (testing "a new branch is created on top of the base branch, pushed, and a PR opened"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            _ (delete-remote-pr-branch! origin)
            {:keys [gh-calls out]} (open-pr! work)]
        (is (= "{:deps {foo/bar {:mvn/version \"3\"}}}"
               (git! origin "show" (str branch ":deps.edn"))))
        (is (= (git! origin "rev-parse" "main") (git! origin "rev-parse" (str branch "~1"))))
        (is (= "main" (git! work "branch" "--show-current")))
        (is (= "" (git! work "status" "--porcelain")))
        (is (= [["gh" "pr" "create"]] (map #(subvec % 0 3) gh-calls)))
        (is (not (str/includes? out "::warning::")))))))

(defn- add-local-root-dep!
  "Commits a second project, `lib/deps.edn`, to `main` on origin, and leaves an uncommitted update to
  it in `work`, as when updating a project with a `:local/root` dependency on it."
  [work]
  (fs/create-dirs (fs/path work "lib"))
  (spit (str (fs/path work "lib" "deps.edn")) "{:deps {foo/bar {:mvn/version \"1\"}}}\n")
  (git! work "add" "lib/deps.edn")
  (git! work "-c" "commit.gpgsign=false" "commit" "-q" "-m" "add lib" "--" "lib/deps.edn")
  (git! work "push" "-q" "origin" "main")
  (spit (str (fs/path work "lib" "deps.edn")) "{:deps {foo/bar {:mvn/version \"3\"}}}\n"))

(deftest test-open-pr-commits-every-changed-file
  (testing "every changed file is committed to the PR, not only the project file"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            _ (delete-remote-pr-branch! origin)
            _ (add-local-root-dep! work)
            _ (spit (str (fs/path work "untracked.txt")) "not committed")
            _ (open-pr! work)]
        (is (= "{:deps {foo/bar {:mvn/version \"3\"}}}"
               (git! origin "show" (str branch ":deps.edn"))))
        (is (= "{:deps {foo/bar {:mvn/version \"3\"}}}"
               (git! origin "show" (str branch ":lib/deps.edn"))))
        (is (= "deps.edn\nlib/deps.edn" (git! origin "diff" "--name-only" "main" branch))
            "untracked files aren't committed")
        (is (= "main" (git! work "branch" "--show-current")))
        (is (= "?? untracked.txt" (git! work "status" "--porcelain")))))))

(deftest test-update-pr-commits-every-changed-file
  (testing "every changed file is committed when updating a PR"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            _ (add-local-root-dep! work)
            _ (update-pr! work)]
        (is (= "deps.edn\nlib/deps.edn" (git! origin "diff" "--name-only" "main" branch)))
        (is (= "" (git! work "status" "--porcelain")))))))

(deftest test-skipped-pr-discards-every-changed-file
  (testing "when the PR branch has someone else's commits, every changed file is discarded, so it
           isn't committed to another project's PR"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            _ (add-local-root-dep! work)
            _ (push-foreign-commit! root origin)]
        (open-pr! work)
        (is (= "" (git! work "status" "--porcelain")) "skipped when opening a PR")
        (spit (str (fs/path work "deps.edn")) "{:deps {foo/bar {:mvn/version \"3\"}}}\n")
        (spit (str (fs/path work "lib" "deps.edn")) "{:deps {foo/bar {:mvn/version \"3\"}}}\n")
        (update-pr! work)
        (is (= "" (git! work "status" "--porcelain")) "skipped when updating a PR")))))

(deftest test-workspace-changed?
  (with-temp-dir [root]
    (let [{:keys [work]} (init-repo-with-pr-branch root)
          changed? #(#'clojure-dependabot/workspace-changed? (str work))]
      (is (changed?) "a tracked file has changed")
      (git! work "restore" "--" ".")
      (is (not (changed?)))
      (spit (str (fs/path work "untracked.txt")) "x")
      (is (not (changed?)) "untracked files are ignored"))))

(deftest test-update-pr-deleted-branch
  (testing "a PR whose branch was deleted from origin has it pushed again"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            _ (delete-remote-pr-branch! origin)
            {:keys [gh-calls]} (update-pr! work)]
        (is (= "{:deps {foo/bar {:mvn/version \"3\"}}}"
               (git! origin "show" (str branch ":deps.edn"))))
        (is (= (git! origin "rev-parse" "main") (git! origin "rev-parse" (str branch "~1"))))
        (is (= "main" (git! work "branch" "--show-current")))
        (is (= "" (git! work "status" "--porcelain")))
        (is (= [["gh" "pr" "edit" 7]] (map #(subvec % 0 4) gh-calls)))))))

(defn- close-pr! [work & opts]
  (apply run-with-stubbed-gh! #(#'clojure-dependabot/close-pr 7 %) work opts))

(deftest test-close-pr
  (testing "a PR whose branch only has the bot's commit is closed and its branch deleted"
    (with-temp-dir [root]
      (let [{:keys [work]} (init-repo-with-pr-branch root)
            {:keys [gh-calls out]} (close-pr! work)]
        (is (= [["gh" "pr" "close" "--delete-branch"]] (map #(subvec % 0 4) gh-calls)))
        (is (= 7 (last (first gh-calls))) "the PR is closed by number")
        (is (not (str/includes? out "::warning::")))))))

(deftest test-close-pr-keeps-branches-with-other-commits
  (testing "a PR whose branch has someone else's commit is left open, and its branch kept"
    (with-temp-dir [root]
      (let [{:keys [origin work]} (init-repo-with-pr-branch root)
            human-head (push-foreign-commit! root origin)
            {:keys [gh-calls out]} (close-pr! work)]
        (is (= [] gh-calls) "the PR is not closed")
        (is (= human-head (remote-pr-head origin)) "the branch and its commit are kept")
        (is (str/includes? out "::warning::Not closing PR 7"))
        (is (= "main" (git! work "branch" "--show-current")))))))

(defn- with-stubbed-git
  "Calls `f` with git, git-ok?, and `gh` stubbed, and returns the git and gh calls made, in
  order, plus everything logged. The PR branch's tip, if it exists, is the bot's own commit.
  - `remote-branch?`: whether fetching the PR branch succeeds, i.e. it exists on origin
  - `gh-fails?`: whether `gh` calls throw (the exception is caught and recorded as a `[:threw msg]` call)"
  [f & {:keys [remote-branch? gh-fails?]}]
  (let [calls (atom [])
        out (with-out-str
              (with-redefs [babashka.process/sh bail
                            clojure-dependabot/git (fn [dir & args]
                                                     (is (= "/workspace" dir))
                                                     (swap! calls conj (into [:git] args))
                                                     {:out (if (or (= ["config" "user.email"] args) (= "log" (first args)))
                                                             "bot@example.com\n"
                                                             "")})
                            clojure-dependabot/git-ok? (fn [dir & args]
                                                         (is (= "/workspace" dir))
                                                         (swap! calls conj (into [:git-ok?] args))
                                                         (case (first args)
                                                           "fetch" (boolean remote-branch?)
                                                           "diff" false))
                            clojure-dependabot/gh (fn [dir & args]
                                                    (is (= "/workspace" dir) "gh runs in the workspace")
                                                    (swap! calls conj (into ["gh"] args))
                                                    (when gh-fails?
                                                      (throw (ex-info "gh failed" {})))
                                                    {:out ""})]
                (try
                  (f)
                  (catch clojure.lang.ExceptionInfo e
                    (swap! calls conj [:threw (ex-message e)])))))]
    {:calls @calls :out out}))

(defn- call-matches? [prefix call]
  (= (seq prefix) (seq (take (count prefix) call))))

(defn- in-order?
  "Whether a call matching each prefix was made, in this order (other calls may be in between)."
  [calls & prefixes]
  (loop [calls calls
         [prefix & more :as prefixes] prefixes]
    (cond
      (empty? prefixes) true
      (empty? calls) false
      (call-matches? prefix (first calls)) (recur (rest calls) more)
      :else (recur (rest calls) prefixes))))

(def ^:private git-write-commands
  #{"switch" "checkout" "commit" "push" "restore" "reset" "merge" "rebase"})

(defn- git-writes
  "The git calls that change the workspace or the remote."
  [calls]
  (filterv #(and (= :git (first %)) (git-write-commands (second %))) calls))

(def ^:private switch-to-base [:git "switch" "main"])

(defn- ends-on-base-branch? [calls]
  (= switch-to-base (last (git-writes calls))))

(deftest test-open-pr-gh-fails
  (testing "the base branch is checked out again when opening the PR fails"
    (let [{:keys [calls]} (with-stubbed-git #(#'clojure-dependabot/open-pr pr-opts)
                            :remote-branch? false :gh-fails? true)]
      (is (in-order? calls ["gh" "pr" "create"] switch-to-base))
      (is (ends-on-base-branch? calls))
      (is (= [:threw "gh failed"] (last calls)) "the error is still thrown, after switching back"))))

(deftest test-update-pr-gh-fails
  (testing "the base branch is checked out again when editing the PR fails"
    (let [{:keys [calls]} (with-stubbed-git #(#'clojure-dependabot/update-pr 7 pr-opts)
                            :remote-branch? true :gh-fails? true)]
      (is (in-order? calls ["gh" "pr" "edit" 7] switch-to-base))
      (is (ends-on-base-branch? calls))
      (is (= [:threw "gh failed"] (last calls)) "the error is still thrown, after switching back"))))

(deftest test-ref->branch
  (let [ref->branch #'clojure-dependabot/ref->branch]
    (is (= "main" (ref->branch "refs/heads/main")))
    (is (= "feature/refs/heads/x" (ref->branch "refs/heads/feature/refs/heads/x")))
    (is (= "main" (ref->branch "main")))))

(deftest test-parse-ignore-dependencies
  (is (= (parse-ignore-dependencies "foo:bar:1.2.3") (seq [{:group-id "foo" :artifact-id "bar" :version "1.2.3"}])))
  (is (= (parse-ignore-dependencies "foo:bar") (seq [{:group-id "foo" :artifact-id "bar"}]))))

(deftest test-fetch-dependabot-alerts
  (testing "paginated responses parse all arrays of responses"
    (with-redefs [clojure-dependabot/gh-api-dependabot-alerts mock-gh-api-dependabot-alerts]
      (let [parsed-results (clojure-dependabot/fetch-dependabot-alerts {})]
        (is (= (->> parsed-results
                    (map :number)
                    (into #{}))
               #{1 2}))))))

(deftest test-install-local-dependencies
  (testing "local JARs are installed from the scan root within the workspace, not the process's working directory"
    (doseq [[directory expected-dir] [[nil "/workspace"]
                                      ["sub" "/workspace/sub"]]]
      (let [calls (atom [])]
        (with-redefs [babashka.process/sh bail
                      clojure-dependabot/sh (fn [opts & args] (swap! calls conj [(:dir opts) (vec args)]))]
          (#'clojure-dependabot/install-local-dependencies
            {:github-workspace "/workspace"
             :directory directory
             :local-dependencies "libs/foo.jar:com.example:foo:1.0.0:jar"}))
        (is (= [[expected-dir ["mvn" "-ntp" "install:install-file"
                               "-Dfile=libs/foo.jar" "-DgroupId=com.example" "-DartifactId=foo"
                               "-Dversion=1.0.0" "-Dpackaging=jar"]]]
               @calls)
            (str "directory: " (pr-str directory)))))))

(deftest test-maven-package-url
  (let [maven-package-url #'clojure-dependabot/maven-package-url
        dep {:group-id "com.example" :artifact-id "foo" :version "1.0.0" :type "jar" :classifier ""}]
    (is (= "pkg:maven/com.example/foo@1.0.0?type=jar" (maven-package-url dep)))
    (is (= "pkg:maven/com.example/foo@1.0.0?classifier=sources&type=jar"
           (maven-package-url (assoc dep :classifier "sources")))
        "qualifiers are sorted, as package URLs require")
    (is (= "pkg:maven/com.example/foo@1.0.0" (maven-package-url (dissoc dep :type :classifier))))))

(deftest test-snapshot-resolved
  (let [snapshot-resolved #'clojure-dependabot/snapshot-resolved
        purl #(str "pkg:maven/" % "/" % "@0.1.0?type=jar")
        entry (fn [id relationship & children]
                [(purl id) {:package_url (purl id)
                            :relationship relationship
                            :scope "runtime"
                            :dependencies (mapv purl children)}])]
    (testing "the project itself is left out, its children are direct, and the rest indirect"
      (is (= (into {} [(entry "child-1" "direct" "child-1-1" "child-1-2")
                       (entry "child-1-1" "indirect" "child-1-1-1")
                       (entry "child-1-1-1" "indirect")
                       (entry "child-1-2" "indirect")
                       (entry "child-2" "direct")])
             (snapshot-resolved (json-resource "maven-dependencies.json")))))

    (testing "a package reached through several paths is merged, preferring direct and runtime"
      (let [dep (fn [id scope & children]
                  (cond-> {:group-id id :artifact-id id :version "0.1.0" :type "jar" :scope scope}
                    children (assoc :children (vec children))))
            tree {:group-id "project" :artifact-id "project" :version "0.1.0"
                  :children [(dep "a" "compile" (dep "shared" "test" (dep "x" "test")))
                             (dep "shared" "compile" (dep "y" "compile"))]}
            shared (get (snapshot-resolved tree) (purl "shared"))]
        (is (= "direct" (:relationship shared)))
        (is (= "runtime" (:scope shared)))
        (is (= [(purl "x") (purl "y")] (:dependencies shared)))))

    (testing "test dependencies are development dependencies"
      (is (= "development"
             (-> (snapshot-resolved {:children [{:group-id "t" :artifact-id "t" :version "0.1.0" :type "jar" :scope "test"}]})
                 (get (purl "t"))
                 :scope))))))

(deftest test-mvn-scan
  (testing "each project's snapshot names the project file as its manifest, not the generated pom.xml"
    (let [submitted (atom [])
          calls (atom [])
          files [{:full-path "/ws/clj/deps.edn" :project-path "clj/deps.edn"}
                 {:full-path "/ws/lein/project.clj" :project-path "lein/project.clj"}]
          opts {:github-repository "owner/repo"
                :github-token "token"
                :github-ref "refs/heads/main"
                :github-sha "abc123"
                :github-run-id "42"}]
      (with-redefs [babashka.process/sh bail
                    clojure-dependabot/sh (fn [opts & args]
                                            (swap! calls conj [(:dir opts) (vec args)])
                                            (when (= "gh" (first args))
                                              (is (= {"GH_TOKEN" "token"} (:extra-env opts)))
                                              (swap! submitted conj (json/parse-string (:in opts))))
                                            {:out ""})
                    clojure-dependabot/mvn-tree (fn [dir]
                                                  {:text ""
                                                   :json {:group-id "p" :artifact-id "p" :version "1"
                                                          :children [{:group-id "g" :artifact-id (str (fs/file-name dir)) :version "1" :type "jar" :scope "compile"}]}})]
        (let [scanned (atom nil)]
          (with-out-str (reset! scanned (#'clojure-dependabot/mvn-scan files opts)))
          (is (= [["clj/deps.edn" "clj"] ["lein/project.clj" "lein"]]
                 (map (juxt :project-path #(-> % :dep-tree :json :children first :artifact-id)) @scanned))
              "each project is returned with its own dependency tree, for the summaries")))
      (is (= [["/ws/clj" ["clojure" "-X:deps" "mvn-pom"]]
              ["/ws/clj" ["git" "ls-files" "--" "pom.xml"]]
              [nil ["gh" "api" "--method" "POST" "-H" "Accept: application/vnd.github+json"
                    "/repos/owner/repo/dependency-graph/snapshots" "--input" "-"]]
              ["/ws/lein" ["lein" "pom"]]
              ["/ws/lein" ["git" "ls-files" "--" "pom.xml"]]
              [nil ["gh" "api" "--method" "POST" "-H" "Accept: application/vnd.github+json"
                    "/repos/owner/repo/dependency-graph/snapshots" "--input" "-"]]]
             @calls))
      (is (= [["clj/deps.edn"] ["lein/project.clj"]] (map #(keys (get % "manifests")) @submitted)))
      (is (= [{"source_location" "clj/deps.edn"} {"source_location" "lein/project.clj"}]
             (map #(get-in % ["manifests" (ffirst (get % "manifests")) "file"]) @submitted)))
      (is (= [["pkg:maven/g/clj@1?type=jar"] ["pkg:maven/g/lein@1?type=jar"]]
             (map #(-> % (get "manifests") first val (get "resolved") keys) @submitted))
          "each project's dependency tree is built from its own directory")
      (is (= [{"correlator" "clj/deps.edn" "id" "42"} {"correlator" "lein/project.clj" "id" "42"}]
             (map #(get % "job") @submitted))
          "each project replaces its own previous snapshot")
      (is (every? #(and (= "abc123" (get % "sha")) (= "refs/heads/main" (get % "ref"))) @submitted)))))

(deftest test-mvn-scan-deletes-pom
  (with-temp-dir [workspace]
    (let [pom (fs/path workspace "pom.xml")
          file {:full-path (str (fs/path workspace "deps.edn")) :project-path "deps.edn"}
          scan! (fn [submit]
                  (with-redefs [babashka.process/sh bail
                                clojure-dependabot/sh (fn [_opts & args]
                                                        (when (= ["clojure" "-X:deps" "mvn-pom"] args)
                                                          (spit (str pom) "<project/>"))
                                                        {:out ""})
                                clojure-dependabot/mvn-tree (fn [_dir]
                                                              (is (fs/exists? pom) "the tree is built from the generated pom.xml")
                                                              {:text "" :json {}})
                                clojure-dependabot/submit-snapshot submit]
                    (with-out-str (#'clojure-dependabot/mvn-scan [file] {}))))]
      (testing "the generated pom.xml is deleted after the snapshot is submitted"
        (scan! noop)
        (is (not (fs/exists? pom))))
      (testing "the generated pom.xml is deleted even when submitting fails"
        (is (thrown? Exception (scan! (fn [& _] (throw (ex-info "submit failed" {}))))))
        (is (not (fs/exists? pom)))))))

(deftest test-mvn-scan-restores-tracked-pom
  (testing "a pom.xml tracked by git is restored rather than deleted, so its deletion isn't committed to a PR"
    (with-temp-dir [workspace]
      (let [pom (fs/path workspace "pom.xml")
            file {:full-path (str (fs/path workspace "deps.edn")) :project-path "deps.edn"}
            real-sh @#'clojure-dependabot/sh]
        (git! workspace "init" "-q")
        (spit (str pom) "<project>original</project>")
        (git! workspace "add" "pom.xml")
        (git! workspace "-c" "user.name=test" "-c" "user.email=test@example.com" "-c" "commit.gpgsign=false"
              "commit" "-q" "-m" "add pom")
        (with-redefs [clojure-dependabot/sh (fn [opts & args]
                                              (if (= ["clojure" "-X:deps" "mvn-pom"] args)
                                                (do (spit (str pom) "<project>generated</project>") {:out ""})
                                                (apply real-sh opts args)))
                      clojure-dependabot/mvn-tree (fn [_dir]
                                                    (is (= "<project>generated</project>" (slurp (str pom))))
                                                    {:text "" :json {}})
                      clojure-dependabot/submit-snapshot noop]
          (with-out-str (#'clojure-dependabot/mvn-scan [file] {})))
        (is (= "<project>original</project>" (slurp (str pom))))
        (is (= "" (git! workspace "status" "--porcelain")))))))

(def ^:private generated-pom
  "A pom.xml as `clojure -X:deps mvn-pom` generates it, with the CLI's own Clojure dependency."
  (str "<project>\n"
       "  <dependencies>\n"
       "    <dependency>\n"
       "      <groupId>org.clojure</groupId>\n"
       "      <artifactId>clojure</artifactId>\n"
       "      <version>1.12.7</version>\n"
       "    </dependency>\n"
       "    <dependency>\n"
       "      <groupId>hiccup</groupId>\n"
       "      <artifactId>hiccup</artifactId>\n"
       "      <version>2.0.0</version>\n"
       "    </dependency>\n"
       "  </dependencies>\n"
       "</project>\n"))

(deftest test-remove-clojure-dependency
  (let [pom ((var-get #'clojure-dependabot/remove-clojure-dependency) generated-pom)]
    (is (not (str/includes? pom "<artifactId>clojure</artifactId>")))
    (is (str/includes? pom "<artifactId>hiccup</artifactId>") "other dependencies are kept")
    (is (str/includes? pom "<dependencies>\n    <dependency>\n      <groupId>hiccup</groupId>"))))

(deftest test-read-bb-edn
  (testing "a bb.edn whose tasks have code that isn't EDN is read"
    (with-temp-dir [dir]
      (let [path (str (fs/path dir "bb.edn"))]
        (spit path (str "{:deps {foo/bar {:mvn/version \"1\"}}\n"
                        " :tasks {a (run! #(println %) [1])\n"
                        "         b (re-find #\"x+\" \"xx\")}}"))
        (is (= {'foo/bar {:mvn/version "1"}}
               (:deps (#'clojure-dependabot/read-bb-edn path))))))))

(deftest test-bb-edn->deps-edn
  (is (= {:deps {'foo/bar {:mvn/version "1"}
                 'local/lib {:local/root "/ws/lib"}
                 'abs/lib {:local/root "/abs/lib"}
                 'git/lib {:git/url "https://example.com/lib.git" :git/sha "abc"}}
          :mvn/repos {"private" {:url "https://example.com/maven"}}}
         (#'clojure-dependabot/bb-edn->deps-edn
           {:paths ["src"]
            :deps {'not/these {:mvn/version "1"}}
            :mvn/repos {"private" {:url "https://example.com/maven"}}
            :tasks {'test {:extra-deps {'task/dep {:mvn/version "1"}} :task '(println)}}}
           {'foo/bar {:mvn/version "1"}
            'local/lib {:local/root "../lib"}
            'abs/lib {:local/root "/abs/lib"}
            'git/lib {:git/url "https://example.com/lib.git" :git/sha "abc"}}
           "/ws/bb"))
      "the given dependencies, with :local/root made absolute, and the bb.edn's Maven repositories"))

(deftest test-bb-edn-dep-sets
  (let [bb-edn-dep-sets #'clojure-dependabot/bb-edn-dep-sets
        deps {'a/a {:mvn/version "1"}}]
    (testing "the :deps, and each distinct task :extra-deps along with the :deps, as the tasks run with both"
      (is (= [{:label ":deps" :deps deps :task? false}
              {:label ":extra-deps of lint, test" :deps (assoc deps 'b/b {:mvn/version "1"}) :task? true}
              {:label ":extra-deps of release" :deps (assoc deps 'c/c {:mvn/version "1"}) :task? true}]
             (bb-edn-dep-sets {:deps deps
                               :tasks {:requires '([clojure.string :as str])
                                       'test {:extra-deps {'b/b {:mvn/version "1"}} :task '(println)}
                                       'lint {:extra-deps {'b/b {:mvn/version "1"}} :task '(println)}
                                       'release {:extra-deps {'c/c {:mvn/version "1"}}}
                                       'plain {:task '(println)}
                                       'short '(println)
                                       :not-a-task {:extra-deps {'d/d {:mvn/version "1"}}}}}))
          "keys that aren't symbols aren't tasks, so babashka doesn't use their :extra-deps"))
    (testing "tasks' :extra-deps without :deps"
      (is (= [{:label ":extra-deps of t" :deps {'b/b {:mvn/version "1"}} :task? true}]
             (bb-edn-dep-sets {:tasks {'t {:extra-deps {'b/b {:mvn/version "1"}}}}}))))
    (testing "no dependencies"
      (is (empty? (bb-edn-dep-sets {:tasks {'t '(println)}})))
      (is (empty? (bb-edn-dep-sets {}))))))

(defn- scan-bb-edn!
  "Runs `mvn-scan` on a workspace's bb.edn with `content`, next to a deps.edn, with the pom.xml
  generation stubbed to write `generated-pom`. Returns what was scanned and submitted."
  [workspace content]
  (spit (str (fs/path workspace "bb.edn")) content)
  (spit (str (fs/path workspace "deps.edn")) "{:deps {not/bb {:mvn/version \"1\"}}}")
  (let [file {:full-path (str (fs/path workspace "bb.edn")) :project-path "bb.edn"}
        pom-dirs (atom [])
        trees (atom [])
        submitted (atom [])
        scanned (atom nil)]
    (with-redefs [babashka.process/sh bail
                  clojure-dependabot/sh (fn [opts & args]
                                          (is (= ["clojure" "-X:deps" "mvn-pom"] args))
                                          (swap! pom-dirs conj (:dir opts))
                                          (spit (str (fs/path (:dir opts) "pom.xml")) generated-pom)
                                          {:out ""})
                  ;; each Maven dependency is a direct dependency in the tree
                  clojure-dependabot/mvn-tree (fn [dir]
                                                (let [deps-edn (read-string (slurp (str (fs/path dir "deps.edn"))))]
                                                  (swap! trees conj {:deps-edn deps-edn
                                                                     :pom (slurp (str (fs/path dir "pom.xml")))})
                                                  {:text "tree"
                                                   :json {:group-id "p" :artifact-id "p"
                                                          :children (for [[lib coord] (sort-by key (:deps deps-edn))
                                                                          :when (:mvn/version coord)]
                                                                      {:group-id (namespace lib) :artifact-id (name lib)
                                                                       :version (:mvn/version coord) :type "jar" :scope "compile"})}}))
                  clojure-dependabot/submit-snapshot (fn [snapshot _opts] (swap! submitted conj snapshot))]
      (with-out-str (reset! scanned (#'clojure-dependabot/mvn-scan [file] {}))))
    {:pom-dirs @pom-dirs :trees @trees :submitted @submitted :scanned @scanned}))

(deftest test-mvn-scan-bb-edn
  (with-temp-dir [workspace]
    (let [{:keys [pom-dirs trees submitted scanned]}
          (scan-bb-edn! workspace (str "{:deps {hiccup/hiccup {:mvn/version \"2.0.0\"}\n"
                                       "        local/lib {:local/root \"lib\"}}\n"
                                       " :tasks {a #(println %)}}"))
          [pom-dir] pom-dirs
          [{:keys [deps-edn pom]}] trees]
      (testing "the pom.xml is generated from the bb.edn's dependencies, outside the workspace"
        (is (= 1 (count pom-dirs)))
        (is (not (str/starts-with? pom-dir workspace)) "not next to the deps.edn, whose dependencies would be mixed in")
        (is (= {:deps {'hiccup/hiccup {:mvn/version "2.0.0"}
                       'local/lib {:local/root (str (fs/path workspace "lib"))}}}
               deps-edn)))
      (testing "the Clojure CLI's own Clojure dependency is removed, as babashka doesn't use it"
        (is (not (str/includes? pom "<artifactId>clojure</artifactId>")))
        (is (str/includes? pom "<artifactId>hiccup</artifactId>")))
      (testing "nothing is left behind"
        (is (not (fs/exists? pom-dir)))
        (is (= #{"bb.edn" "deps.edn"} (set (map (comp str fs/file-name) (fs/list-dir workspace))))))
      (testing "the snapshot names the bb.edn as its manifest"
        (is (= ["bb.edn"] (map #(-> % :manifests keys first) submitted)))
        (is (= ["pkg:maven/hiccup/hiccup@2.0.0?type=jar"]
               (-> submitted first :manifests (get "bb.edn") :resolved keys))))
      (is (= ";; :deps\ntree" (-> scanned first :dep-tree :text))))))

(deftest test-mvn-scan-bb-edn-task-extra-deps
  (with-temp-dir [workspace]
    (let [{:keys [trees submitted scanned]}
          (scan-bb-edn! workspace (str "{:deps {a/a {:mvn/version \"1\"}}\n"
                                       " :tasks {test {:extra-deps {b/b {:mvn/version \"1\"}} :task (run! #(prn %) [])}\n"
                                       "         lint {:extra-deps {b/b {:mvn/version \"1\"}}}\n"
                                       "         old {:extra-deps {a/a {:mvn/version \"0.9\"}}}}}"))
          resolved (-> submitted first :manifests (get "bb.edn") :resolved)]
      (testing "each distinct set of :extra-deps is resolved with the :deps, as the tasks run with both"
        (is (= [{'a/a {:mvn/version "1"}}
                {'a/a {:mvn/version "1"} 'b/b {:mvn/version "1"}}
                {'a/a {:mvn/version "0.9"}}]
               (map (comp :deps :deps-edn) trees))))
      (testing "every set is in the bb.edn's one snapshot, with dependencies only tasks use as development"
        (is (= {"pkg:maven/a/a@1?type=jar" ["direct" "runtime"]
                "pkg:maven/b/b@1?type=jar" ["direct" "development"]
                "pkg:maven/a/a@0.9?type=jar" ["direct" "development"]}
               (update-vals resolved (juxt :relationship :scope)))))
      (testing "the summary has each set's tree"
        (is (= ";; :deps\ntree\n;; :extra-deps of lint, test\ntree\n;; :extra-deps of old\ntree"
               (-> scanned first :dep-tree :text)))))))

(deftest test-mvn-scan-bb-edn-keeps-declared-clojure
  (with-temp-dir [workspace]
    (let [{:keys [trees]} (scan-bb-edn! workspace "{:deps {org.clojure/clojure {:mvn/version \"1.12.7\"}}}")]
      (is (str/includes? (:pom (first trees)) "<artifactId>clojure</artifactId>")
          "a bb.edn that depends on Clojure itself keeps it"))))

(deftest test-mvn-scan-bb-edn-without-deps
  (testing "a bb.edn with only tasks gets an empty snapshot, without running Maven, and no summary"
    (with-temp-dir [workspace]
      (let [{:keys [pom-dirs submitted scanned]} (scan-bb-edn! workspace "{:tasks {a (println \"hi\")}}")]
        (is (empty? pom-dirs))
        (is (= [{}] (map #(-> % :manifests (get "bb.edn") :resolved) submitted))
            "a snapshot submitted while it had dependencies is replaced")
        (is (nil? (-> scanned first :dep-tree)))
        (let [summary (str (fs/path workspace "summary.html"))]
          (with-out-str
            (#'clojure-dependabot/vuln-summaries [] nil
                                                  (conj scanned {:project-path "deps.edn" :dep-tree {:text ""}})
                                                  {:github-step-summary summary}))
          (is (str/includes? (slurp summary) "<h1>deps.edn</h1>"))
          (is (not (str/includes? (slurp summary) "bb.edn"))))))))

;; a task-only bb.edn whose dependencies are in a private Maven repo the action can't reach
(deftest test-mvn-scan-bb-edn-unresolvable
  (with-temp-dir [workspace]
    (fs/create-dirs (fs/path workspace "tools/release"))
    (spit (str (fs/path workspace "tools/release/bb.edn"))
          (str "{:tasks {release {:extra-deps {com.acme/internal-cli {:mvn/version \"1.2.0\"}}\n"
               "                  :task (exec 'acme.release/run)}}}"))
    (let [files [{:full-path (str (fs/path workspace "tools/release/bb.edn")) :project-path "tools/release/bb.edn"}
                 {:full-path "/ws/clj/deps.edn" :project-path "clj/deps.edn"}
                 {:full-path "/ws/lein/project.clj" :project-path "lein/project.clj"}]
          submitted (atom [])
          scanned (atom nil)
          out (with-redefs [babashka.process/sh bail
                            clojure-dependabot/sh (fn [opts & args]
                                                    (when (and (= ["clojure" "-X:deps" "mvn-pom"] args)
                                                               (str/includes? (:dir opts) "clojure-dependabot-bb-edn-"))
                                                      (throw (ex-info "Process erred"
                                                                      {:err "Could not find artifact com.acme:internal-cli:jar:1.2.0\n"})))
                                                    {:out ""})
                            clojure-dependabot/mvn-tree (fn [_dir] {:text "tree" :json {:group-id "p" :artifact-id "p"}})
                            clojure-dependabot/submit-snapshot (fn [snapshot _opts] (swap! submitted conj snapshot))]
                (with-out-str (reset! scanned (#'clojure-dependabot/mvn-scan files {}))))]
      (testing "the bb.edn is skipped with a warning naming it and the error"
        (is (warned-about? out "tools/release/bb.edn"))
        (is (str/includes? out "Could not find artifact com.acme:internal-cli")))
      (testing "the projects after it are still scanned and submitted"
        (is (= ["clj/deps.edn" "lein/project.clj"] (map #(-> % :manifests keys first) @submitted)))
        (is (= [nil "tree" "tree"] (map #(-> % :dep-tree :text) @scanned))))
      (testing "no snapshot is submitted for the bb.edn, so its last one isn't emptied"
        (is (not-any? #(contains? (:manifests %) "tools/release/bb.edn") @submitted)))
      (testing "the summary leaves out the bb.edn"
        (let [summary (str (fs/path workspace "summary.html"))]
          (with-out-str (#'clojure-dependabot/vuln-summaries [] nil @scanned {:github-step-summary summary}))
          (is (str/includes? (slurp summary) "<h1>clj/deps.edn</h1>"))
          (is (not (str/includes? (slurp summary) "bb.edn"))))))))

(deftest test-vuln-summary-keeps-columns-without-cve
  (let [vuln-summary #'clojure-dependabot/vuln-summary
        alert {:number 1
               :html-url "https://example.com/1"
               :dependency {:manifest-path "deps.edn" :package {:name "foo:bar"}}
               :security-advisory {:severity "high" :ghsa-id "GHSA-xxxx-xxxx-xxxx" :cve-id nil}
               :security-vulnerability {:first-patched-version {:identifier "1.2.3"}}}
        html (vuln-summary {:project-path "deps.edn" :dep-tree {:text ""}} [alert] nil)
        row (re-find #"<tbody><tr>.*?</tr>" html)]
    (is (= 6 (count (re-seq #"<td>" row))) "every column gets a cell, even without a CVE")
    (is (str/includes? row "<td></td><td>1.2.3</td>") "the empty CVE cell keeps \"Patched In\" in its column")))

(deftest test-check-on-default-branch
  (let [check-on-default-branch #'clojure-dependabot/check-on-default-branch]
    (is (= "master" (check-on-default-branch "refs/heads/master" "master")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must run on the default branch \(master\)"
                          (check-on-default-branch "refs/heads/feature" "master")))
    (is (thrown? clojure.lang.ExceptionInfo (check-on-default-branch "refs/pull/1/merge" "master"))
        "a ref that isn't a branch is rejected too")))

(defn- init-nested-repo!
  "A git repository at `root`/repo (as actions/checkout's `path: repo` makes), with project files
  at its root and in `sub`. Returns the repository's path."
  [root]
  (let [repo (fs/path root "repo")]
    (fs/create-dirs (fs/path repo "sub"))
    (git! root "init" "-q" (str repo))
    (spit (str (fs/path repo "deps.edn")) "{}")
    (spit (str (fs/path repo "sub" "deps.edn")) "{}")
    (git! repo "add" ".")
    (str repo)))

(deftest test-scan-root
  (let [scan-root #'clojure-dependabot/scan-root]
    (is (= "/ws" (scan-root "/ws" nil)))
    (is (= "/ws" (scan-root "/ws" "")))
    (is (= "/ws/sub" (scan-root "/ws" "./sub/")) "normalized")
    (is (= "/ws/sub" (scan-root "/ws" "other/../sub")))))

(deftest test-resolve-workspace
  (let [resolve-workspace #'clojure-dependabot/resolve-workspace]
    (with-temp-dir [root]
      (let [repo (init-nested-repo! root)]
        (testing "the workspace is the repository"
          (is (= {:github-workspace repo :directory "sub"}
                 (resolve-workspace {:github-workspace repo :directory "sub"})))
          (is (= {:github-workspace repo :directory ""}
                 (resolve-workspace {:github-workspace repo}))))
        (testing "the repository is checked out into a subdirectory of the workspace"
          (is (= {:github-workspace repo :directory ""}
                 (resolve-workspace {:github-workspace root :directory "repo"})))
          (is (= {:github-workspace repo :directory "sub"}
                 (resolve-workspace {:github-workspace root :directory "./repo/sub"}))))
        (testing "a directory outside any repository"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not in a git repository"
                                (resolve-workspace {:github-workspace root}))))))))

(deftest test-list-files
  (let [list-files #'clojure-dependabot/list-files
        resolve-workspace #'clojure-dependabot/resolve-workspace]
    (with-temp-dir [root]
      (let [repo (init-nested-repo! root)
            listed (fn [opts]
                     (set (map :full-path (list-files "deps.edn" (resolve-workspace opts)))))]
        (testing "paths are joined with the repository, not the workspace it's checked out in"
          (is (= #{(str (fs/path repo "deps.edn")) (str (fs/path repo "sub" "deps.edn"))}
                 (listed {:github-workspace root :directory "repo" :include-subdirectories true}))))
        (testing "without subdirectories, a directory that isn't normalized still finds its files"
          (is (= #{(str (fs/path repo "sub" "deps.edn"))}
                 (listed {:github-workspace repo :directory "./sub/" :include-subdirectories false})))
          (is (= #{(str (fs/path repo "deps.edn"))}
                 (listed {:github-workspace root :directory "repo/./" :include-subdirectories false}))))))))
