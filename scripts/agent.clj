;; Agent-harness comparison: the same long-form edit tasks, done by a general coding agent
;; (Swival or Claude Code) on the local model, in a scratch copy of the repo. The final target form
;; is then scored by run.clj's strict judge, so results line up with variants A, K, T5D.
;;
;;   bb scripts/agent.clj go --agents swival,claude --tasks uuid-04,... --samples 1 --out results/runs-agent.edn
;;   bb scripts/agent.clj judge --in results/runs-agent.edn --out results/strict-agent.edn
;;
;; Commands are named go/judge so run.clj's own command dispatch (loaded below) stays inert.

(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.edn :as edn] '[cheshire.core :as json])

(load-file (str (fs/parent (fs/absolutize *file*)) "/run.clj"))
(in-ns 'run)

(def agent-root (str (fs/temp-dir) "/cljdelim-agent"))
(def model orig)
(def base-url "http://127.0.0.1:8124")
(def max-turns 14)
(def timeout-ms (* 15 60 1000))

;; what an agent gets of each repo: code, tests, build/lint config. No CLAUDE.md, .env, docs, .swival.
;; build.clj and bin/ are read by canonical-edn's version-test; without them the suite fails before any edit.
(def copy-items ["src" "test" "bb.edn" "deps.edn" ".clj-kondo/config.edn" "build.clj" "bin"])

(defn scratch-repo [task agent s & [tag]]
  (let [dir (str agent-root "/" agent (some->> tag (str "-")) "/" (name (:id task)) "-s" s)
        src (str dev-dir "/" (:repo task))]
    (fs/delete-tree dir)
    (fs/create-dirs dir)
    (doseq [it copy-items :let [from (str src "/" it)] :when (fs/exists? from)]
      (if (fs/directory? from)
        (fs/copy-tree from (str dir "/" it))
        (do (fs/create-dirs (fs/parent (str dir "/" it))) (fs/copy from (str dir "/" it)))))
    (p/shell {:dir dir :out :string :err :string} "git" "init" "-q")
    (p/shell {:dir dir :out :string :err :string} "git" "add" "-A")
    (p/shell {:dir dir :out :string :err :string} "git" "-c" "user.name=x" "-c" "user.email=x@x" "commit" "-qm" "start")
    dir))

(defn task-prompt [task & [variant]]
  (str "In the file " (:file task) ", change the function `" (:var task) "`:\n\n"
       (:instruction task) "\n\n"
       "Edit the file in place. Only change that function. "
       "The project's tests run with `bb test:bb`."
       (when (= variant "kondo")
         (str " Before you finish, run `clj-kondo --lint " (:file task)
              "` and fix any errors it reports in your change."))))

(defn run-swival [dir prompt s]
  (let [report (str dir "/../" (fs/file-name dir) "-swival-report.json")
        r (p/shell {:dir dir :out :string :err :string :continue true :timeout timeout-ms
                    :extra-env {"OPENAI_API_KEY" "local"}}
                   "swival" "--provider" "generic" "--base-url" base-url "--model" model
                   "--max-context-tokens" "131072" "--max-turns" (str max-turns)
                   "--commands" "bb,clj-kondo,ls,git,grep,cat"
                   "--no-web-search"
                   "--extra-body" (json/generate-string {:chat_template_kwargs {:enable_thinking false}})
                   "--temperature" (if (zero? s) "0" "0.6")
                   "--report" report prompt)
        rep (when (fs/exists? report) (try (json/parse-string (slurp report) true) (catch Exception _ nil)))]
    {:exit (:exit r) :stdout-tail (let [o (str (:out r))] (subs o (max 0 (- (count o) 1500))))
     :stderr-tail (let [o (str (:err r))] (subs o (max 0 (- (count o) 1500))))
     :report rep}))

(defn run-claude [dir prompt s]
  (let [cfg (str agent-root "/claude-config")
        _ (fs/create-dirs cfg)
        r (p/shell {:dir dir :in "" :out :string :err :string :continue true :timeout timeout-ms
                    :extra-env {"ANTHROPIC_BASE_URL" base-url
                                "ANTHROPIC_API_KEY" "local"
                                "ANTHROPIC_DEFAULT_HAIKU_MODEL" model
                                "ANTHROPIC_DEFAULT_SONNET_MODEL" model
                                "ANTHROPIC_DEFAULT_OPUS_MODEL" model
                                "CLAUDE_CONFIG_DIR" cfg
                                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" "1"
                                "DISABLE_TELEMETRY" "1"
                                "MAX_THINKING_TOKENS" "0"}}
                   "claude" "-p" "--bare" "--model" model
                   "--max-turns" (str max-turns)
                   "--output-format" "json" "--no-session-persistence"
                   "--strict-mcp-config" "--disable-slash-commands"
                   "--permission-mode" "dontAsk"
                   "--allowedTools" "Read,Edit,Write,Grep,Glob,Bash(bb *),Bash(clj-kondo *),Bash(ls *),Bash(git *),Bash(cat *),Bash(grep *)"
                   "--" prompt)
        res (try (json/parse-string (:out r) true) (catch Exception _ nil))]
    {:exit (:exit r) :result res
     :stdout-tail (when-not res (let [o (str (:out r))] (subs o (max 0 (- (count o) 1500)))))
     :stderr-tail (let [o (str (:err r))] (subs o (max 0 (- (count o) 1500))))}))

(defn outcome
  "What the agent left: the target form as now in the file, and what else changed."
  [task dir]
  (let [path (str dir "/" (:file task))
        src (when (fs/exists? path) (slurp path))
        zl (when src (try (find-target src (:var task)) (catch Exception _ nil)))
        form (some-> zl z/string)
        orig-src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        orig-form (z/string (find-target orig-src (:var task)))
        ;; the file with the original target put back: equal to the original iff only the target changed
        others-changed? (when (and src form)
                          (not= orig-src (str/replace-first src form orig-form)))
        stat (:out (p/shell {:dir dir :out :string :err :string :continue true} "git" "status" "--porcelain"))]
    {:content form :target-changed? (and form (not= form orig-form))
     :others-changed? others-changed? :git-status (str/trim (str stat))}))

(defn go! [{:keys [agents tasks samples out prompt]}]
  (let [ts (select-tasks (load-tasks) (some-> tasks (str/split #",")))
        as (str/split (or agents "swival,claude") #",")
        n (parse-long (or samples "1"))
        outf (str root "/" (or out "results/runs-agent.edn"))
        done (if (fs/exists? outf)
               (set (map (comp (juxt :agent :task :sample) edn/read-string) (remove str/blank? (str/split-lines (slurp outf)))))
               #{})]
    (doseq [a as t ts s (range (inc n)) :when (not (done [a (:id t) s]))]
      (let [dir (scratch-repo t a s prompt)
            prompt-text (task-prompt t prompt)
            t0 (System/currentTimeMillis)
            res (try (case a "swival" (run-swival dir prompt-text s) "claude" (run-claude dir prompt-text s))
                     (catch Exception ex {:error (ex-message ex)}))
            wall (- (System/currentTimeMillis) t0)
            o (outcome t dir)
            hidden (when (:content o) (run-check t (:content o)))
            rec (merge {:agent a :task (:id t) :sample s :model model :wall-ms wall :dir dir :prompt-variant (or prompt "plain")
                        :at (str (java.time.Instant/now))}
                       o res
                       {:check-pass? (boolean (:check-pass? hidden))})]
        (spit outf (str (pr-str rec) "\n") :append true)
        (println (format "%-7s %-8s s%d exit=%s %.0fs target-changed=%s others-changed=%s pass=%s"
                         a (name (:id t)) s (:exit res) (/ wall 1000.0) (:target-changed? o) (:others-changed? o) (:check-pass? rec)))
        (flush)))))

(defn judge! [{:keys [in out]}]
  (alter-var-root #'work-dir (constantly (str (fs/temp-dir) "/cljdelim-work-strict")))
  (let [rs (map edn/read-string (remove str/blank? (str/split-lines (slurp (str root "/" in)))))
        tasks (into {} (map (juxt :id identity) (load-tasks)))
        outf (str root "/" out)]
    (spit outf "")
    (doseq [r rs :let [t (tasks (:task r))]]
      (let [j (if (and (:content r) (:target-changed? r))
                (try (strict-judge t (:content r)) (catch Exception ex {:error (ex-message ex)}))
                {:no-change true :strict-pass? false})
            rec (merge (select-keys r [:agent :task :sample :prompt-variant :check-pass? :others-changed?]) j)]
        (spit outf (str (pr-str rec) "\n") :append true)
        (println (:agent r) (name (:task r)) (:sample r) (select-keys j [:hidden-pass? :suite-ok? :lint-ok? :strict-pass? :no-change]))))))

(let [[cmd & args] *command-line-args*
      opts (parse-args args)]
  (case cmd
    "go" (go! opts)
    "judge" (judge! opts)
    (println "usage: bb scripts/agent.clj go|judge ...")))
