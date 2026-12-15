;; scripts/run.clj — Phase 3 harness: delimiter tokenization experiment.
;;
;;   bb scripts/run.clj verify [--tasks id,id]           ; task sanity: original fails, reference passes,
;;                                                        ; one-line condense reads back equal
;;   bb scripts/run.clj run [--variants A,B] [--tasks id,id] [--samples 3] [--think on]
;;                                                        ; appends to results/runs.edn, skips runs already there
;;   bb scripts/run.clj run-r1 --port 8124 --out results/runs-refactor.edn  ; R1 edits on R's refactors
;;   bb scripts/run.clj run-r2 --port 8124 --out results/runs-refactor.edn [--rounds 2]  ; R + kondo/test repair rounds
;;   bb scripts/run.clj show-prompt <task-id> [variant]  ; print the messages a variant would send
;;
;; Server: experiment oMLX on 127.0.0.1:8125 (scripts/exp-server.sh).
(ns run
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [edamame.core :as e]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as rp]
            [rewrite-clj.zip :as z]))

(def root (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(def dev-dir (str (fs/home) "/Development"))
;; --port 8124 switches to the dev server and its log; --out picks another runs file.
(def server (atom {:url "http://127.0.0.1:8125/v1/chat/completions"
                   :log (str (fs/home) "/.omlx-exp/logs/exp-server.out")}))
(def servers {"8125" {:url "http://127.0.0.1:8125/v1/chat/completions"
                      :log (str (fs/home) "/.omlx-exp/logs/exp-server.out")}
              "8124" {:url "http://127.0.0.1:8124/v1/chat/completions"
                      :log (str (fs/home) "/.omlx-dev/logs/server.log")}})
(def runs-file-default (str root "/results/runs.edn"))
(def runs-file runs-file-default)
(def work-dir (str (fs/temp-dir) "/cljdelim-work"))

;; CLJDELIM_MODEL switches every variant to another served model (e.g. Inkling-2-Mini-oQ4e-mtp).
(def orig (or (System/getenv "CLJDELIM_MODEL") "Qwen4-35B-A3B-oQ6e-mtp"))
(def variants
  (array-map
   "A"  {:model orig}
   "A1" {:model orig :one-line true}
   "B"  {:model orig :logit-bias -3}
   "D"  {:model orig :grammar true}
   "C"  {:model (str orig "-cljdelim")}
   "C1" {:model (str orig "-cljdelim") :one-line true}
   "C0" {:model (str orig "-cljdelim-nosup")}
   ;; refactor-first: split the form into small helpers (checked against the repo's tests),
   ;; then edit, replying with only the changed/added forms. Falls back to a direct edit (A)
   ;; when the refactor does not keep behavior.
   "R"  {:model orig :refactor true}
   ;; test-driven: tests first, then edit until green; abstain otherwise (see run-tdd)
   "T"  {:model orig :tdd true}
   ;; spec writer / coder / blind dispute judge (see run-t2)
   "T2" {:model orig :t2 true}
   ;; acceptance criteria in prose; coder writes the tests (see run-t3 / run-t4)
   "T3" {:model orig :t3 true}
   "T4" {:model orig :t4 true}
   ;; same, plus up to 2 syntax-only repair rounds (clj-kondo / parse / load problems) that do not
   ;; count against the logic rounds
   "T3K" {:model orig :t3 true :repair 2}
   "T4K" {:model orig :t4 true :repair 2}
   ;; code first, tests after: recorded behavior reviewed against the criteria (see run-t5)
   "T5" {:model orig :t5 true :repair 2}
   ;; T5 + old vs new on inputs the spec writer generates before the code exists (option 2)
   "T5D" {:model orig :t5 true :repair 2 :diff true}
   ;; T5 + the spec writer predicts each example's result before seeing it (option 3)
   "T5P" {:model orig :t5 true :repair 2 :predict true}
   ;; direct edit + clj-kondo loop (no tests)
   "K"   {:model orig :k true}))

;; ---------------------------------------------------------------------------
;; tasks

(defn load-tasks []
  (->> (fs/glob (str root "/tasks") "*.edn")
       (map str) sort
       (mapcat (comp edn/read-string slurp))
       vec))

(defn select-tasks [tasks ids]
  (if ids (filterv #(contains? (set ids) (name (:id %))) tasks) tasks))

;; ---------------------------------------------------------------------------
;; reading Clojure

(def parse-opts
  {:all true :read-cond :allow :features #{:clj}
   :auto-resolve (fn [k] (if (= :current k) 'user k))
   :readers (fn [t] (fn [v] (list 'tagged t v)))})

(def def-ops #{"def" "defn" "defn-" "defmacro" "defonce" "defmulti" "defprotocol" "defrecord"})

(defn- non-ws [node] (remove n/whitespace-or-comment? (n/children node)))

(defn def-name
  "Name string of a def-like list node, or nil."
  [node]
  (when (= :list (n/tag node))
    (let [[op nm] (non-ws node)]
      (when (and op (contains? def-ops (n/string op)) nm)
        (let [nm (if (= :meta (n/tag nm)) (last (non-ws nm)) nm)]
          (n/string nm))))))

(defn find-target
  "zloc of the def-like form named var-name (top level or inside a reader conditional)."
  [src var-name]
  (z/find (z/of-string src) z/next #(= (str var-name) (def-name (z/node %)))))

(defn ns-header
  "Namespace name and alias lines for the prompt."
  [src]
  (let [form (first (e/parse-string-all src parse-opts))
        reqs (->> form (filter seq?) (filter #(= :require (first %))) (mapcat rest))
        aliases (for [r reqs :when (vector? r)
                      :let [m (apply hash-map (rest r))] :when (:as m)]
                  (str (:as m) " = " (first r)))]
    (str "Namespace: " (second form)
         (when (seq aliases) (str "\nAliases: " (str/join ", " aliases))))))

;; one-line condensing: comments dropped, whitespace runs -> one space,
;; multi-line strings -> \n escapes. Checked by reading back.
(defn condense [node]
  (cond
    (and (= :multi-line (n/tag node)))
    (let [v (n/sexpr node)] (n/token-node v (pr-str v)))

    (n/inner? node)
    (let [kids (->> (n/children node) (remove n/whitespace-or-comment?) (map condense))
          tag (n/tag node)
          sep (fn [ks] (butlast (interleave ks (repeat (n/spaces 1)))))]
      (n/replace-children node
                          ;; not :reader-macro / :namespaced-map: `#?(`, `#:a{` take no space
                          (if (#{:list :vector :map :set :fn :meta :uneval} tag)
                            (vec (sep kids))
                            (vec kids))))
    :else node))

(defn one-line [form-str]
  (let [out (n/string (condense (rp/parse-string form-str)))]
    (when-not (= (pr-str (e/parse-string form-str parse-opts)) (pr-str (e/parse-string out parse-opts)))
      (throw (ex-info "condensed form does not read back equal" {:form form-str :out out})))
    out))

;; ---------------------------------------------------------------------------
;; output analysis

(defn strip-fences [s]
  (let [s (str/trim (or s ""))
        s (str/trim (str/replace s #"(?s)^.*</think>" ""))]
    (if-let [[_ inner] (re-find #"(?s)```[a-zA-Z]*\n?(.*?)```" s)]
      (str/trim inner)
      s)))

(defn delims-balanced?
  "Lexer-aware delimiter balance check (skips strings, regexes, chars, comments)."
  [s]
  (let [close {\) \( \] \[ \} \{}
        n (count s)]
    (loop [i 0 stack () mode :code]
      (if (>= i n)
        (and (= mode :code) (empty? stack))
        (let [c (.charAt ^String s i)]
          (case mode
            :string  (cond (= c \\) (recur (+ i 2) stack :string)
                           (= c \") (recur (inc i) stack :code)
                           :else (recur (inc i) stack :string))
            :comment (recur (inc i) stack (if (= c \newline) :code :comment))
            :code    (cond (= c \") (recur (inc i) stack :string)
                           (= c \;) (recur (inc i) stack :comment)
                           (= c \\) (recur (+ i 2) stack :code)
                           (#{\( \[ \{} c) (recur (inc i) (conj stack c) :code)
                           (close c) (if (= (peek stack) (close c))
                                       (recur (inc i) (pop stack) :code)
                                       false)
                           :else (recur (inc i) stack :code))))))))

(defn analyze [content var-name]
  (let [s (strip-fences content)
        forms (try (e/parse-string-all s parse-opts) (catch Exception ex {:error (ex-message ex)}))
        parses? (vector? forms)]
    {:form-str s
     :delims-balanced? (delims-balanced? s)
     :parses? parses?
     :parse-error (when-not parses? (:error forms))
     :n-forms (when parses? (count forms))
     :single-form? (and parses? (= 1 (count forms)))
     :name-kept? (boolean (when (and parses? (seq forms))
                            (some-> (try (rp/parse-string s) (catch Exception _ nil)) def-name (= (str var-name)))))}))

;; ---------------------------------------------------------------------------
;; validation: splice into a scratch copy of the repo, run the check in a fresh bb

(defn repo-copy [repo]
  (let [dst (str work-dir "/" repo)]
    (when-not (fs/exists? dst)
      (fs/create-dirs dst)
      (doseq [d ["src" "test"]] (fs/copy-tree (str dev-dir "/" repo "/" d) (str dst "/" d))))
    dst))

(defn ascii-pr
  "pr-str with every non-ASCII char as \\uXXXX, so lone surrogates survive the UTF-8 script file."
  [x]
  (let [s (pr-str x) sb (StringBuilder.)]
    (doseq [c s] (if (< (int c) 128) (.append sb c) (.append sb (format "\\u%04x" (int c)))))
    (str sb)))

(defn check-script [{:keys [requires asserts tests]}]
  (str "(def __res (atom {}))\n"
       "(defn throws-data [f] (try (f) nil (catch Throwable t (or (ex-data t) {:ex (str t)}))))\n"
       "(try (require " (str/join " " (map #(str "'" (pr-str %)) requires)) ")\n"
       "  (swap! __res assoc :evals? true)\n"
       "  (catch Throwable t (swap! __res assoc :evals? false :error (str (ex-message t) \" \" (some-> t ex-cause ex-message)))))\n"
       "(when (:evals? @__res)\n"
       "  (swap! __res assoc :asserts\n"
       "    [" (str/join "\n     "
                         (for [a asserts]
                           (str "(try (boolean " (ascii-pr a) ") (catch Throwable t (str \"EX \" (ex-message t))))")))
       "])\n"
       (when (seq tests)
         (str "  (require 'clojure.test " (str/join " " (map #(str "'" %) tests)) ")\n"
              "  (let [w (java.io.StringWriter.)]\n"
              "    (swap! __res assoc :tests (select-keys (binding [clojure.test/*test-out* w]\n"
              "      (clojure.test/run-tests " (str/join " " (map #(str "'" %) tests)) ")) [:test :pass :fail :error])\n"
              "      :test-out (let [s (str w) i (or (some #(clojure.string/index-of s %) [\"FAIL in\" \"ERROR in\"]) 0)]\n"
              "                  (subs s i (min (count s) (+ i 12000))))))\n"))
       ")\n"
       "(println \"RESULT\" (pr-str @__res))\n"))

(defn in-reader-cond?
  "Is the target form a branch of a reader conditional, like #?(:clj (defn- f ...))?"
  [src var-name]
  (= :reader-macro (some-> (find-target src var-name) z/up z/up z/tag)))

(defn wrap-group
  "Several forms cannot share one reader-conditional branch: wrap them in (do ...) there."
  [src var-name text]
  (if (and (in-reader-cond? src var-name)
           (< 1 (count (try (non-ws (rp/parse-string-all text)) (catch Exception _ [nil nil])))))
    (str "(do\n" text ")")
    text))

(defn run-check
  "Splice form-str in place of the task's target form (nil = keep original), run the check.
  extra: {relative-path content} written into the scratch repo for this check only."
  ([task form-str] (run-check task form-str nil))
  ([{:keys [repo file var check]} form-str extra]
  (let [dir (repo-copy repo)
        path (str dir "/" file)
        pristine (slurp (str dev-dir "/" repo "/" file))
        saved (into {} (for [[rel _] extra :let [f (str dir "/" rel)]] [rel (when (fs/exists? f) (slurp f))]))]
    (doseq [[rel content] extra] (spit (str dir "/" rel) content))
    (try
      (let [src (if form-str
                  (z/root-string (z/replace (find-target pristine var) (rp/parse-string-all (wrap-group pristine var form-str))))
                  pristine)]
        (spit path src)
        (let [script (str dir "/__check.clj")
              _ (spit script (check-script check))
              proc (p/process {:dir dir :out :string :err :string} "bb" "-cp" "src:test" script)
              res (deref proc 120000 ::timeout)]
          (if (= res ::timeout)
            (do (p/destroy-tree proc) {:evals? false :error "check timeout"})
            (let [line (some #(when (str/starts-with? % "RESULT ") (subs % 7)) (str/split-lines (:out res)))
                  r (if line (edn/read-string line) {:evals? false :error (str "no result: " (subs (str (:err res)) 0 (min 400 (count (:err res)))))})
                  asserts (:asserts r)
                  t (:tests r)]
              (assoc r :check-pass? (boolean (and (:evals? r) (seq asserts) (every? true? asserts)
                                                  (or (nil? t) (zero? (+ (:fail t) (:error t)))))))))))
      (catch Exception ex {:evals? false :check-pass? false :error (str "splice: " (ex-message ex))})
      (finally (spit path pristine)
               ;; restore files the extra map replaced, delete the ones it added
               (doseq [[rel old] saved]
                 (if old (spit (str dir "/" rel) old) (fs/delete-if-exists (str dir "/" rel)))))))))

;; ---------------------------------------------------------------------------
;; prompts and requests

(def system-prompt
  (str "You are a Clojure form editor. You receive a namespace header, one top-level form, and an "
       "instruction. Reply with exactly one top-level Clojure form: the complete replacement for the "
       "given form, with the instruction applied. Keep the same def name. Keep reader conditionals "
       "(#?) for every platform. No prose, no explanations, no Markdown code fences."))

(defn messages [task variant-cfg]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        form (if (:one-line variant-cfg) (one-line form) form)]
    [{:role "system" :content (cond-> system-prompt
                                (:one-line variant-cfg) (str " Emit the form on a single line."))}
     {:role "user" :content (str (ns-header src) "\n\nForm:\n" form "\n\nInstruction: " (:instruction task))}]))

(def bias-ids (delay (json/parse-string (slurp (str root "/results/phase1/bias_delim_ids.json")))))
(def grammar (delay (slurp (str root "/scripts/clojure-form.ebnf"))))

(defn request-body [task variant-cfg temperature think?]
  (cond-> {:model (:model variant-cfg)
           :messages (messages task variant-cfg)
           :temperature temperature
           :max_tokens (if think? 12000 4096)
           :chat_template_kwargs {:enable_thinking think?}}
    (:logit-bias variant-cfg) (assoc :logit_bias (into {} (map (fn [i] [(str i) (:logit-bias variant-cfg)]) @bias-ids)))
    (:grammar variant-cfg) (assoc :structured_outputs {:grammar @grammar})))

(defn log-size [] (let [l (:log @server)] (if (fs/exists? l) (fs/size l) 0)))

(defn mtp-stats
  "MTP summary lines the server logged since byte offset off."
  [off]
  (let [new (with-open [raf (java.io.RandomAccessFile. ^String (:log @server) "r")]
              (let [len (.length raf) buf (byte-array (max 0 (- len off)))]
                (.seek raf off) (.readFully raf buf) (String. buf "UTF-8")))
        ;; one request can log several segments (finish=parked ... then finish=stop): sum them.
        ;; copy=a/b: tokens drafted by copying from the prompt (accepted/proposed), separate from
        ;; accept=a/b, the MTP head's own drafts.
        segs (for [line (str/split-lines new)
                   :let [m (re-find #"MTP\[\d+\] finish=(\w+) tokens=(\d+) cycles=(\d+) tok/cycle=[\d.]+ accept=(\d+)/(\d+)" line)]
                   :when m
                   :let [[_ fin tok cyc acc tot] m
                         [_ ca ct] (re-find #" copy=(\d+)/(\d+)" line)]]
               {:finish fin :tokens (parse-long tok) :cycles (parse-long cyc)
                :accepted (parse-long acc) :drafted (parse-long tot)
                :copy-accepted (some-> ca parse-long) :copy-proposed (some-> ct parse-long)})]
    (when (seq segs)
      (let [sum (fn [k] (reduce + (keep k segs)))]
        {:segments (count segs) :finish (:finish (last segs))
         :tokens (sum :tokens) :cycles (sum :cycles)
         :tok-per-cycle (when (pos? (sum :cycles)) (double (/ (sum :tokens) (sum :cycles))))
         :accepted (sum :accepted) :drafted (sum :drafted)
         :copy-accepted (sum :copy-accepted) :copy-proposed (sum :copy-proposed)}))))

(defn call-model [body]
  (let [;; Inkling's template ignores enable_thinking; its "thinking off" is reasoning_effort "none"
        body (cond-> body
               (and (str/includes? (str (:model body)) "Inkling")
                    (false? (get-in body [:chat_template_kwargs :enable_thinking])))
               (assoc-in [:chat_template_kwargs :reasoning_effort] "none"))
        off (log-size)
        t0 (System/currentTimeMillis)
        resp (http/post (:url @server) {:headers {"content-type" "application/json"}
                             :body (json/generate-string body)
                             :timeout 900000 :throw false})
        wall (- (System/currentTimeMillis) t0)
        _ (Thread/sleep 300)                       ; let the server flush its log line
        r (json/parse-string (:body resp) true)]
    (if (not= 200 (:status resp))
      {:http-status (:status resp) :error (str (:body resp)) :wall-ms wall}
      (let [m (get-in r [:choices 0 :message]) u (:usage r)]
        {:content (:content m)
         :reasoning-chars (count (or (:reasoning_content m) (:reasoning m) ""))
         :finish-reason (get-in r [:choices 0 :finish_reason])
         :prompt-tokens (:prompt_tokens u) :completion-tokens (:completion_tokens u)
         :reasoning-tokens (get-in u [:completion_tokens_details :reasoning_tokens])
         :cached-tokens (get-in u [:prompt_tokens_details :cached_tokens])
         :ttft (:time_to_first_token u) :gen-tps (:generation_tokens_per_second u)
         :model-load-s (:model_load_duration u) :total-time-s (:total_time u)
         :wall-ms wall :mtp (mtp-stats off)}))))

;; ---------------------------------------------------------------------------
;; variant R: refactor first, then edit the small pieces

(def test-suites
  {"canonical-edn" '[cedn.number-test cedn.order-test cedn.core-test cedn.emit-test cedn.error-test
                     cedn.schema-test cedn.token-test cedn.reader-test cedn.xplatform-test]
   "uuidv7.cljc"   '[uuidv7.core-test]})

(def refactor-prompt
  (str "You are a Clojure refactoring tool. You receive a namespace header and one top-level form. "
       "Refactor it into smaller functions without changing its behavior: extract cohesive parts into "
       "separate private helper functions (defn-), each short and doing one thing. Give helpers names "
       "that are unlikely to clash with other vars in the namespace. Keep the original def name, "
       "arities, docstring and reader conditionals (#?) for every platform. Reply with only the "
       "Clojure forms: helpers first, the original-named form last. No prose, no Markdown code fences."))

(def group-edit-prompt
  (str "You are a Clojure form editor. You receive a namespace header, a group of top-level forms "
       "(helper functions followed by a main form), and an instruction. Apply the instruction. Reply "
       "with only the forms you change or add, each one complete. Do not repeat forms you leave "
       "unchanged. Keep the def names of forms you change. Keep reader conditionals (#?) for every "
       "platform. No prose, no explanations, no Markdown code fences."))

(defn group-forms
  "Top-level forms of s as [{:name :str}], or nil if s does not parse."
  [s]
  (try (vec (for [nd (non-ws (rp/parse-string-all s))] {:name (def-name nd) :str (n/string nd)}))
       (catch Exception _ nil)))

(defn group-str [forms] (str/join "\n\n" (map :str forms)))

(defn merge-group
  "Replace forms in group by def name with those in reply; new forms go before the main form."
  [group reply]
  (let [by-name (into {} (map (juxt :name identity) (filter :name reply)))
        known (set (map :name group))
        added (remove #(known (:name %)) reply)
        replaced (mapv #(get by-name (:name %) %) group)]
    (vec (concat (butlast replaced) added [(last replaced)]))))

(defn behavior
  "What the repo does with form-str in place of the target: task asserts + the repo's test suite.
  extra: replaced/added files, e.g. updated test files."
  [task form-str & [extra]]
  (-> (run-check (update task :check assoc :tests (get test-suites (:repo task))) form-str extra)
      (select-keys [:evals? :asserts :tests :error :test-out])))

(def baseline-behavior (memoize (fn [task] (behavior task nil))))

(defn user-msg [task body]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))]
    (str (ns-header src) "\n\n" body)))

(defn chat [model system user temp]
  (call-model {:model model :temperature temp :max_tokens 4096
               :chat_template_kwargs {:enable_thinking false}
               :messages [{:role "system" :content system} {:role "user" :content user}]}))

(defn run-refactor-first [task cfg temp]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        r1 (chat (:model cfg) refactor-prompt (user-msg task (str "Form:\n" form)) temp)
        s1 (strip-fences (:content r1))
        group (when (delims-balanced? s1) (group-forms s1))
        shape-ok? (and (seq group) (= (str (:var task)) (:name (last group))))
        base (baseline-behavior task)
        after (when shape-ok? (behavior task (group-str group)))
        refactor-ok? (boolean (and shape-ok? (:evals? after)
                                   (= (dissoc base :error :test-out) (dissoc after :error :test-out))))
        step1 {:refactor-ok? refactor-ok?
               :refactor-shape-ok? (boolean shape-ok?)
               :refactor-behavior (when after (dissoc after :asserts :test-out))
               :refactor-content (:content r1)
               :refactor-tokens (:completion-tokens r1) :refactor-wall-ms (:wall-ms r1)
               :refactor-finish (:finish-reason r1)
               :n-helpers (when group (dec (count group)))
               :main-lines (when shape-ok? (count (str/split-lines (:str (last group)))))
               :orig-lines (count (str/split-lines form))}]
    (if-not refactor-ok?
      ;; fall back to a direct edit, as an agent would
      (let [r2 (call-model (request-body task cfg temp false))
            an (when (:content r2) (analyze (:content r2) (:var task)))
            chk (when (:parses? an) (run-check task (:form-str an)))]
        (merge (dissoc r2 :completion-tokens :wall-ms) step1 (dissoc an :form-str)
               {:fallback true
                :edit-tokens (:completion-tokens r2)
                :completion-tokens (+ (or (:refactor-tokens step1) 0) (or (:completion-tokens r2) 0))
                :wall-ms (+ (or (:wall-ms r1) 0) (or (:wall-ms r2) 0))}
               (select-keys chk [:evals? :check-pass? :asserts :tests])
               (when-let [e (:error chk)] {:check-error e})))
      (let [r2 (chat (:model cfg) group-edit-prompt
                     (user-msg task (str "Forms:\n" (group-str group) "\n\nInstruction: " (:instruction task)))
                     temp)
            s2 (strip-fences (:content r2))
            reply (when (delims-balanced? s2) (group-forms s2))
            merged (when (seq reply) (group-str (merge-group group reply)))
            chk (when merged (run-check task merged))]
        (merge (dissoc r2 :completion-tokens :wall-ms) step1
               {:fallback false
                :delims-balanced? (delims-balanced? s2)
                :parses? (boolean (seq reply))
                :n-reply-forms (count reply)
                :reply-names (mapv :name reply)
                :edit-tokens (:completion-tokens r2)
                :completion-tokens (+ (or (:refactor-tokens step1) 0) (or (:completion-tokens r2) 0))
                :wall-ms (+ (or (:wall-ms r1) 0) (or (:wall-ms r2) 0))}
               (select-keys chk [:evals? :check-pass? :asserts :tests])
               (when-let [e (:error chk)] {:check-error e}))))))

(declare done-keys)

;; variant R1: R's accepted refactors, edited in one-line form (one form per line).
(def group-edit-prompt-1
  (str group-edit-prompt " Each form is given on a single line; emit each form you return on a "
       "single line too, one form per line."))

(defn run-r1
  "Edit step only, on the refactor recorded in R record r."
  [task r]
  (let [group (group-forms (strip-fences (:refactor-content r)))
        group1 (mapv (fn [f] (assoc f :str (try (one-line (:str f)) (catch Exception _ (:str f))))) group)
        r2 (chat orig group-edit-prompt-1
                 (user-msg task (str "Forms:\n" (str/join "\n" (map :str group1))
                                     "\n\nInstruction: " (:instruction task)))
                 (:temperature r))
        s2 (strip-fences (:content r2))
        reply (when (delims-balanced? s2) (group-forms s2))
        merged (when (seq reply) (group-str (merge-group group reply)))
        chk (when merged (run-check task merged))]
    (merge r2
           {:refactor-from-sample (:sample r) :n-helpers (:n-helpers r)
            :refactor-tokens (:refactor-tokens r)
            :edit-tokens (:completion-tokens r2)
            :delims-balanced? (delims-balanced? s2)
            :parses? (boolean (seq reply))
            :n-reply-forms (count reply)
            :reply-names (mapv :name reply)}
           (select-keys chk [:evals? :check-pass? :asserts :tests])
           (when-let [e (:error chk)] {:check-error e}))))

(defn run-r1! [_opts]
  (let [rs (->> (str/split-lines (slurp runs-file)) (remove str/blank?) (map edn/read-string))
        tasks (into {} (map (juxt :id identity) (load-tasks)))
        done (done-keys)]
    (doseq [r rs :when (and (= "R" (:variant r)) (:refactor-ok? r))
            :let [t (tasks (:task r)) k ["R1" (:id t) (:sample r) false]] :when (not (done k))]
      (let [res (try (run-r1 t r) (catch Exception ex {:error (str "request: " (ex-message ex))}))
            rec (merge {:variant "R1" :task (:id t) :kind (:kind t) :sample (:sample r)
                        :temperature (:temperature r) :think false :model orig
                        :at (str (java.time.Instant/now)) :server (:url @server)}
                       res)]
        (spit runs-file (str (pr-str rec) "\n") :append true)
        (println (format "R1  %-10s s%d parse=%-5s bal=%-5s eval=%-5s pass=%-5s edit-tok=%-5s %.1fs"
                         (name (:id t)) (:sample r) (:parses? rec) (:delims-balanced? rec) (:evals? rec)
                         (:check-pass? rec) (:edit-tokens rec) (/ (or (:wall-ms rec) 0) 1000.0)))
        (flush)))))

;; variant R2: R plus up to 2 repair rounds for a refactor that fails its checks.
;; Problems fed back: new clj-kondo errors (linted in the real file, so the ns context is there),
;; else the behavior difference (load error or failing test output).

(defn kondo-errors
  "clj-kondo errors for file text src, linted as path (for ns/lang)."
  [src path]
  (let [res (p/shell {:in src :out :string :err :string :continue true}
                     "clj-kondo" "--lint" "-" "--filename" path
                     "--config" "{:output {:format :edn}}")
        findings (try (:findings (edn/read-string (:out res))) (catch Exception _ nil))]
    (->> findings (filter #(= :error (:level %)))
         (map #(select-keys % [:row :col :type :message])))))

(defn splice-text
  "File text with the target form replaced by text (string level: works for unbalanced text)."
  [task text]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        i (str/index-of src form)
        wrapped (wrap-group src (:var task) text)]
    {:src (str (subs src 0 i) wrapped (subs src (+ i (count form))))
     :offset-line (+ (count (filter #(= \newline %) (subs src 0 i)))
                     (if (= wrapped text) 0 1))}))

(def baseline-kondo
  (memoize (fn [task] (set (map (juxt :type :message)
                                (kondo-errors (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
                                              (str dev-dir "/" (:repo task) "/" (:file task))))))))

(defn refactor-problems
  "nil if the refactor text s is accepted, else a description of what is wrong."
  [task s]
  (let [{:keys [src offset-line]} (splice-text task s)
        path (str dev-dir "/" (:repo task) "/" (:file task))
        new-errs (remove #((baseline-kondo task) ((juxt :type :message) %)) (kondo-errors src path))
        group (when (delims-balanced? s) (group-forms s))]
    (cond
      (seq new-errs)
      {:kind :lint
       :text (str "clj-kondo reports errors in your forms (line:col counted from the start of your reply):\n"
                  (str/join "\n" (for [e new-errs]
                                   (str "- " (- (:row e) offset-line) ":" (:col e) " " (:message e)))))}

      (not (and (seq group) (= (str (:var task)) (:name (last group)))))
      {:kind :shape
       :text (str "Your reply must be the helper forms followed by the form named " (:var task) ", last.")}

      :else
      (let [base (baseline-behavior task)
            after (behavior task (group-str group))]
        (when-not (and (:evals? after) (= (dissoc base :error :test-out) (dissoc after :error :test-out)))
          {:kind :behavior
           :text (str "The refactor changes behavior.\n"
                      (if-not (:evals? after)
                        (str "Loading the namespace fails: " (:error after))
                        (str "Before: tests " (pr-str (:tests base)) ", asserts " (pr-str (:asserts base)) "\n"
                             "After:  tests " (pr-str (:tests after)) ", asserts " (pr-str (:asserts after))
                             (when (seq (:test-out after))
                               (str "\nFirst failures:\n"
                                    (str/replace (:test-out after) (str (fs/canonicalize work-dir) "/" (:repo task) "/") ""))))))})))))

(defn run-r2
  "Repair rounds on R record r's refactor, then the R edit step."
  [task r max-rounds]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        temp (:temperature r)
        ;; Each repair request is: original request + the latest attempt + its problems.
        ;; Earlier failed attempts and their feedback are dropped, so the prompt does not grow
        ;; and the shared prefix (system + original form) stays in the prefix cache.
        base-msgs [{:role "system" :content refactor-prompt}
                   {:role "user" :content (user-msg task (str "Form:\n" form))}]]
    (loop [content (:refactor-content r) round 0 rounds [] tokens (:refactor-tokens r) wall (:refactor-wall-ms r)]
      (let [s (strip-fences content)
            prob (refactor-problems task s)]
        (if (and prob (< round max-rounds))
          (let [msgs (conj base-msgs {:role "assistant" :content content}
                           {:role "user" :content (str (:text prob) "\n\nReply with the complete corrected group of forms, helpers first, " (:var task) " last.")})
                res (call-model {:model orig :temperature temp :max_tokens 4096
                                 :chat_template_kwargs {:enable_thinking false} :messages msgs})]
            (recur (:content res) (inc round) (conj rounds {:problem (:kind prob) :tokens (:completion-tokens res)
                                                           :prompt-tokens (:prompt-tokens res) :cached-tokens (:cached-tokens res)})
                   (+ tokens (or (:completion-tokens res) 0)) (+ wall (or (:wall-ms res) 0))))
          (let [group (when-not prob (group-forms s))
                base {:repair-rounds (count rounds) :repairs rounds :refactor-ok? (nil? prob)
                      :final-problem (:kind prob) :final-problem-text (some-> (:text prob) (subs 0 (min 600 (count (:text prob)))))
                      :refactor-tokens tokens :refactor-wall-ms wall :refactor-content content
                      :n-helpers (when group (dec (count group)))}]
            (if-not group
              ;; still broken: same fallback as R (direct edit); reuse R's fallback result
              (merge (select-keys r [:content :edit-tokens :parses? :delims-balanced? :evals? :check-pass? :asserts :tests :check-error])
                     base {:fallback true
                           :completion-tokens (+ tokens (or (:edit-tokens r) 0))
                           :wall-ms (+ wall (- (or (:wall-ms r) 0) (or (:refactor-wall-ms r) 0)))})
              (let [r2 (chat orig group-edit-prompt
                             (user-msg task (str "Forms:\n" (group-str group) "\n\nInstruction: " (:instruction task)))
                             temp)
                    s2 (strip-fences (:content r2))
                    reply (when (delims-balanced? s2) (group-forms s2))
                    merged (when (seq reply) (group-str (merge-group group reply)))
                    chk (when merged (run-check task merged))]
                (merge (dissoc r2 :completion-tokens :wall-ms) base
                       {:fallback false
                        :delims-balanced? (delims-balanced? s2) :parses? (boolean (seq reply))
                        :reply-names (mapv :name reply) :edit-tokens (:completion-tokens r2)
                        :completion-tokens (+ tokens (or (:completion-tokens r2) 0))
                        :wall-ms (+ wall (or (:wall-ms r2) 0))}
                       (select-keys chk [:evals? :check-pass? :asserts :tests])
                       (when-let [e (:error chk)] {:check-error e}))))))))))

(defn run-r2! [{:keys [rounds]}]
  (let [max-rounds (parse-long (or rounds "2"))
        rs (->> (str/split-lines (slurp runs-file)) (remove str/blank?) (map edn/read-string))
        tasks (into {} (map (juxt :id identity) (load-tasks)))
        done (done-keys)]
    (doseq [r rs :when (= "R" (:variant r))
            :let [t (tasks (:task r)) k ["R2" (:id t) (:sample r) false]] :when (not (done k))]
      (let [res (if (:refactor-ok? r)
                  ;; nothing to repair: R2 = R
                  (assoc (dissoc r :variant :at) :repair-rounds 0 :repairs [])
                  (try (run-r2 t r max-rounds) (catch Exception ex {:error (str "r2: " (ex-message ex))})))
            rec (merge {:variant "R2" :task (:id t) :kind (:kind t) :sample (:sample r)
                        :temperature (:temperature r) :think false :model orig
                        :at (str (java.time.Instant/now)) :server (:url @server)}
                       res)]
        (spit runs-file (str (pr-str rec) "\n") :append true)
        (println (format "R2  %-10s s%d refactor-ok=%-5s rounds=%s %s pass=%-5s tok=%s"
                         (name (:id t)) (:sample r) (:refactor-ok? rec) (:repair-rounds rec)
                         (mapv :problem (:repairs rec)) (:check-pass? rec) (:completion-tokens rec)))
        (flush)))))

;; ---------------------------------------------------------------------------
;; variant T: test-driven. 1) the model writes tests for the instruction, which must fail on the
;; current code; 2) it edits the form until its tests pass and the repo suite does not regress;
;; 3) only green code is returned, else it abstains. The task's hidden asserts (never shown to
;; the model) judge whether "green" really means correct.

(def tdd-ns 'tdd-check-test)
(def tdd-file "test/tdd_check_test.clj")

(defn target-ns [task]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))]
    (second (first (e/parse-string-all src parse-opts)))))

(defn tdd-ns-form [task]
  (let [reqs (get-in task [:check :requires])
        tns (target-ns task)
        reqs (if (some #(= tns (first %)) reqs) reqs (conj (vec reqs) [tns]))]
    (str "(ns " tdd-ns "\n  (:require [clojure.test :refer [deftest is testing are]]\n"
         (str/join "\n" (map #(str "            " (pr-str %)) reqs)) "))")))

(defn test-prompt [task]
  (str "You write clojure.test tests for a requested change to a Clojure function, before the change "
       "is made. You receive a namespace header, the current form, and the instruction. Write tests "
       "that pass only once the instruction is implemented correctly: test the changed behavior "
       "specifically, with concrete inputs and expected outputs. The tests go in this namespace:\n\n"
       (tdd-ns-form task) "\n\n"
       "Call private functions through their var, e.g. (#'" (target-ns task) "/some-fn args). "
       "Reply with only deftest forms. No ns form, no prose, no Markdown code fences."))

(defn reference-form [task]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        f (str root "/tasks/ref/" (name (:id task)) ".clj")]
    (cond (fs/exists? f) (slurp f)
          (:ref-edits task) (reduce (fn [s [old new]] (str/replace-first s old new)) form (:ref-edits task)))))

(defn tdd-run
  "Run the model's tests (tests-str) against form-str (nil = current code).
  Returns {:loads? :tests {...} :out str :error str}."
  [task form-str tests-str]
  (let [r (run-check (assoc task :check {:requires (get-in task [:check :requires]) :asserts [] :tests [tdd-ns]})
                     form-str {tdd-file (str (tdd-ns-form task) "\n\n" tests-str "\n")})]
    {:loads? (boolean (:evals? r)) :tests (:tests r) :out (:test-out r) :error (:error r)}))

(defn green? [t] (and (:tests t) (pos? (:test (:tests t))) (zero? (+ (:fail (:tests t)) (:error (:tests t))))))

(defn short-paths [task s]
  (some-> s (str/replace (str (fs/canonicalize work-dir) "/" (:repo task) "/") "")))

(defn test-problem
  "Problem with the tests as written (judged on the current code), or nil if they are usable."
  [task tests-str]
  (let [{:keys [src offset-line]} (let [t (str (tdd-ns-form task) "\n\n" tests-str)] {:src t :offset-line 0})
        lint (->> (kondo-errors src (str dev-dir "/" (:repo task) "/" tdd-file))
                  (remove #(= :unresolved-namespace (:type %))))
        groups (when (delims-balanced? tests-str) (group-forms tests-str))
        run (when (and (empty? lint) (seq groups)) (tdd-run task nil tests-str))
        ns-lines (count (str/split-lines (tdd-ns-form task)))]
    (cond
      (seq lint) (str "clj-kondo reports errors in your tests (line:col from the start of your reply):\n"
                      (str/join "\n" (for [e lint] (str "- " (- (:row e) ns-lines 1) ":" (:col e) " " (:message e)))))
      (empty? groups) "Your reply does not parse as Clojure forms."
      (not (:loads? run)) (str "The test namespace does not load: " (short-paths task (:error run)))
      (zero? (get-in run [:tests :test] 0)) "Your reply contains no deftest."
      (green? run) (str "These tests already pass on the current code, so they do not test the requested "
                        "change. Write tests that fail now and pass only after the change."))))

(defn edit-problem
  "Problem with edited form-str (lint, load, own tests, suite regression), or nil if green."
  [task form-str tests-str]
  (let [{:keys [src offset-line]} (splice-text task form-str)
        path (str dev-dir "/" (:repo task) "/" (:file task))
        lint (remove #((baseline-kondo task) ((juxt :type :message) %)) (kondo-errors src path))]
    (if (seq lint)
      {:kind :lint :text (str "clj-kondo reports errors in your form (line:col from the start of your reply):\n"
                              (str/join "\n" (for [e lint] (str "- " (- (:row e) offset-line) ":" (:col e) " " (:message e)))))}
      (let [own (tdd-run task form-str tests-str)]
        (cond
          (not (:loads? own)) {:kind :load :text (str "Loading the code fails: " (short-paths task (:error own)))}
          (not (green? own)) {:kind :tests :text (str "The tests fail:\n" (short-paths task (:out own)))}
          :else
          (let [base (:tests (baseline-behavior task))
                after (behavior task form-str)
                bad (fn [t] (+ (:fail t 0) (:error t 0)))]
            (when (or (not (:evals? after)) (> (bad (:tests after)) (bad base)))
              {:kind :suite :text (str "Your change breaks existing tests in the repository (before: "
                                       (pr-str base) ", after: " (pr-str (:tests after)) ").\n"
                                       (short-paths task (:test-out after)))})))))))

(defn syntax-problem?
  "Is this problem about form, parsing or linting rather than logic?"
  [prob]
  (if (map? prob)
    (contains? #{:lint :load} (:kind prob))
    (boolean (re-find #"^(clj-kondo reports|Your reply must have|Example \d+ is not a vector|The EXAMPLES section does not parse|Your reply does not parse|(NEW )?TESTS do not load|The examples do not load|UPDATED TESTS: no existing deftest|The (CODE|SIGNATURE|EXAMPLES) section is empty)"
                      (str prob)))))

(defn fix-loop
  "Call the model with base-msgs; while (problem-fn content) is non-nil and rounds remain, send the
  latest attempt + its problem (earlier attempts dropped). With :repair n, up to n extra rounds are
  spent on syntax problems only (see syntax-problem?), asking for a syntax-only fix; they do not count
  against max-rounds. Returns {:content :problem :rounds :repair-rounds :log :tokens :wall-ms}."
  [base-msgs temp max-rounds problem-fn fix-request & [{:keys [repair repair-request]}]]
  (loop [msgs base-msgs round 0 rep 0 log [] tokens 0 wall 0]
    (let [res (call-model {:model orig :temperature temp :max_tokens 4096
                           :chat_template_kwargs {:enable_thinking false} :messages msgs})
          content (strip-fences (:content res))
          prob (problem-fn content)
          tokens (+ tokens (or (:completion-tokens res) 0))
          wall (+ wall (or (:wall-ms res) 0))
          syn? (and prob (syntax-problem? prob))
          log (conj log {:problem (if (map? prob) (:kind prob) (when prob :test)) :syntax? syn? :tokens (:completion-tokens res)
                         :prompt-tokens (:prompt-tokens res) :cached-tokens (:cached-tokens res)})
          next-msgs (fn [req] (conj base-msgs {:role "assistant" :content (:content res)}
                                    {:role "user" :content (str (if (map? prob) (:text prob) prob) "\n\n" req)}))]
      (cond
        (and syn? (< rep (or repair 0)))
        (recur (next-msgs (or repair-request fix-request)) round (inc rep) log tokens wall)
        (and prob (< round max-rounds))
        (recur (next-msgs fix-request) (inc round) rep log tokens wall)
        :else
        {:content content :problem prob :rounds round :repair-rounds rep :log log :tokens tokens :wall-ms wall}))))

(defn run-tdd [task temp]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        ;; 1) tests first
        t (fix-loop [{:role "system" :content (test-prompt task)}
                     {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)))}]
                    temp 2 #(test-problem task %) "Reply with the complete corrected deftest forms.")
        tests (:content t)
        tests-ok? (nil? (:problem t))
        ref (reference-form task)
        tests-vs-ref (when tests-ok? (green? (tdd-run task ref tests)))
        step1 {:test-content tests :test-ok? tests-ok? :test-problem (some-> (:problem t) str (subs 0 (min 300 (count (str (:problem t))))))
               :test-rounds (:rounds t) :test-log (:log t) :tests-pass-reference? tests-vs-ref
               :test-tokens (:tokens t) :test-wall-ms (:wall-ms t)}]
    (if-not tests-ok?
      (merge step1 {:returned? false :abstain :no-valid-test
                    :completion-tokens (:tokens t) :wall-ms (:wall-ms t)})
      ;; 2) edit until green
      (let [e (fix-loop [{:role "system" :content system-prompt}
                         {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)
                                                                    "\n\nThese tests must pass after your change:\n" tests))}]
                        temp 3 #(edit-problem task % tests) "Reply with the complete corrected form.")
            final (:content e)
            returned? (nil? (:problem e))
            an (analyze final (:var task))
            hidden (when (:parses? an) (run-check task (:form-str an)))]
        (merge step1 (dissoc an :form-str)
               {:content final :returned? returned?
                :abstain (when-not returned? (keyword (str "edit-" (name (or (:kind (:problem e)) :unknown)))))
                :edit-rounds (:rounds e) :edit-log (:log e) :edit-tokens (:tokens e)
                :completion-tokens (+ (:tokens t) (:tokens e)) :wall-ms (+ (:wall-ms t) (:wall-ms e))}
               ;; hidden judge, recorded even when T abstains
               (select-keys hidden [:evals? :check-pass? :asserts :tests])
               (when-let [x (:error hidden)] {:check-error x}))))))

;; ---------------------------------------------------------------------------
;; variant T2: three roles in separate contexts.
;;  spec writer: instruction + current form + existing tests -> signature contract, new tests,
;;               updates to existing tests the instruction deliberately changes. Never sees code attempts.
;;  coder:       instruction + contract + tests (read-only) -> form; loops until green.
;;  dispute:     if the coder cannot get green, it may dispute one test; a fresh spec writer judges
;;               it from the instruction alone (KEEP or a corrected test), then the coder retries once.
;; Only green code is returned. The hidden task asserts judge the result.

(defn test-files [task]
  (->> (fs/glob (str dev-dir "/" (:repo task) "/test") "**.{clj,cljc}") (map str) sort
       (map #(str (fs/relativize (str dev-dir "/" (:repo task)) %)))))

(defn deftests-in [src]
  (try (for [nd (non-ws (rp/parse-string-all src))
             :let [[op nm] (when (= :list (n/tag nd)) (non-ws nd))]
             :when (and op (= "deftest" (n/string op)) nm)]
         {:name (n/string nm) :str (n/string nd)})
       (catch Exception _ nil)))

(defn related-tests
  "Existing deftests that mention the target var, as [{:file :name :str}], capped in size."
  [task]
  (let [re (re-pattern (str "/" (java.util.regex.Pattern/quote (str (:var task))) "(?![\\w\\-?!*>])"))
        all (for [f (test-files task)
                  :let [src (slurp (str dev-dir "/" (:repo task) "/" f))]
                  t (deftests-in src) :when (re-find re (:str t))]
              (assoc t :file f))]
    (loop [[t & more] all acc [] size 0]
      (if (or (nil? t) (> (+ size (count (:str t))) 8000)) acc
          (recur more (conj acc t) (+ size (count (:str t))))))))

(defn spec-prompt [task]
  (str "You are the specification writer for a change to a Clojure function. You do not write the "
       "implementation. You receive a namespace header, the current form, the existing tests that "
       "exercise it, and the instruction. Reply in exactly these three sections, in this order:\n\n"
       ";; == SIGNATURE\n"
       "Comment lines (each starting with ;;) giving the coder a precise contract for the function after "
       "the change: name, every arity, each parameter with its type and allowed values or ranges, what "
       "happens on invalid input (exception type, ex-data keys), the return type and possible values, "
       "side effects. Be as specific as you can.\n\n"
       ";; == NEW TESTS\n"
       "deftest forms that pass only once the instruction is implemented correctly; they must fail on "
       "the current code. Concrete inputs and expected outputs. They go in this namespace:\n"
       (tdd-ns-form task) "\n"
       "Call private functions through their var, e.g. (#'" (target-ns task) "/some-fn args).\n\n"
       ";; == UPDATED TESTS\n"
       "Complete replacements (same deftest names) for existing tests whose assertions check the old "
       "behavior that the instruction deliberately changes. Leave the section empty if there are none. "
       "Never weaken a test for any other reason.\n\n"
       "No prose outside the sections, no Markdown code fences."))

(defn split-sections [s]
  (let [parts (str/split (or s "") #"(?m)^;; == ")]
    (into {} (for [p (rest parts)
                   :let [[head & body] (str/split-lines p)]]
               [(str/trim head) (str/trim (str/join "\n" body))]))))

(defn apply-test-updates
  "{rel-path new-content} for test files with deftests replaced by name. Throws on unknown names."
  [task updated-str]
  (let [ups (deftests-in updated-str)
        files (test-files task)]
    (reduce (fn [acc u]
              (let [f (or (some (fn [f] (when (some #(= (:name u) (:name %))
                                                     (deftests-in (get acc f (slurp (str dev-dir "/" (:repo task) "/" f)))))
                                          f)) files)
                          (throw (ex-info (str "UPDATED TESTS: no existing deftest named " (:name u)) {})))
                    src (get acc f (slurp (str dev-dir "/" (:repo task) "/" f)))
                    zl (z/find (z/of-string src) z/right
                               #(when-let [[op nm] (when (= :list (z/tag %)) (non-ws (z/node %)))]
                                  (and (= "deftest" (n/string op)) (= (:name u) (n/string nm)))))]
                (assoc acc f (z/root-string (z/replace zl (rp/parse-string (:str u)))))))
            {} ups)))

(defn spec-problem
  "nil if the spec reply is usable, else a description."
  [task reply]
  (let [{sig "SIGNATURE" new "NEW TESTS" upd "UPDATED TESTS"} (split-sections reply)
        ns-lines (count (str/split-lines (tdd-ns-form task)))
        lint (when (seq new)
               (->> (kondo-errors (str (tdd-ns-form task) "\n\n" new) (str dev-dir "/" (:repo task) "/" tdd-file))
                    (remove #(= :unresolved-namespace (:type %)))))
        updates (when (seq upd) (try (apply-test-updates task upd) (catch Exception ex (ex-message ex))))]
    (cond
      (or (nil? sig) (nil? new) (nil? upd))
      "Your reply must have the three sections ;; == SIGNATURE, ;; == NEW TESTS and ;; == UPDATED TESTS."
      (str/blank? sig) "The SIGNATURE section is empty."
      (seq lint) (str "clj-kondo reports errors in NEW TESTS (line:col from the start of that section):\n"
                      (str/join "\n" (for [e lint] (str "- " (- (:row e) ns-lines 1) ":" (:col e) " " (:message e)))))
      (string? updates) updates
      :else
      (let [run (tdd-run task nil new)]
        (cond
          (not (:loads? run)) (str "NEW TESTS do not load: " (short-paths task (:error run)))
          (zero? (get-in run [:tests :test] 0)) "NEW TESTS contains no deftest."
          (green? run) (str "NEW TESTS already pass on the current code, so they do not test the change. "
                            "Write tests that fail now and pass only after the change."))))))

(defn coder-msgs [task form spec]
  (let [{sig "SIGNATURE" new "NEW TESTS" upd "UPDATED TESTS"} (split-sections spec)]
    [{:role "system" :content system-prompt}
     {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)
                                                "\n\nSpecification:\n" sig
                                                "\n\nThese tests must pass after your change (you cannot change them):\n" new
                                                (when-not (str/blank? upd) (str "\n\n" upd))))}]))

(defn new-failures
  "Failure reports in test-out for tests that did not already fail in the baseline, capped."
  [task test-out]
  (let [name-of #(second (re-find #"(?:FAIL|ERROR) in \((\S+)\)" %))
        chunks #(->> (str/split (or % "") #"\n\n") (filter (fn [c] (re-find #"^(?:FAIL|ERROR) in \(" c))))
        old (set (keep name-of (chunks (:test-out (baseline-behavior task)))))
        fresh (remove #(old (name-of %)) (chunks test-out))
        s (short-paths task (str/join "\n\n" fresh))]
    (subs s 0 (min 2500 (count s)))))

(defn edit-problem-2
  "Like edit-problem, but with the spec's updated repo tests in place."
  [task form-str new-tests updates]
  (let [{:keys [src offset-line]} (splice-text task form-str)
        path (str dev-dir "/" (:repo task) "/" (:file task))
        lint (remove #((baseline-kondo task) ((juxt :type :message) %)) (kondo-errors src path))]
    (if (seq lint)
      {:kind :lint :text (str "clj-kondo reports errors in your form (line:col from the start of your reply):\n"
                              (str/join "\n" (for [e lint] (str "- " (- (:row e) offset-line) ":" (:col e) " " (:message e)))))}
      (let [own (tdd-run task form-str new-tests)]
        (cond
          (not (:loads? own)) {:kind :load :text (str "Loading the code fails: " (short-paths task (:error own)))}
          (not (green? own)) {:kind :tests :text (str "The tests fail:\n" (short-paths task (:out own)))}
          :else
          (let [base (:tests (baseline-behavior task))
                after (behavior task form-str updates)
                bad (fn [t] (+ (:fail t 0) (:error t 0)))]
            (when (or (not (:evals? after)) (> (bad (:tests after)) (bad base)))
              {:kind :suite :text (str "Existing tests in the repository fail:\n" (new-failures task (:test-out after)))})))))))

(def judge-prompt
  (str "You are the specification writer for a change to a Clojure function. A coder could not make one "
       "of your tests pass and claims the test is wrong. You see the instruction, the current form, the "
       "disputed test, the claim, and the output of running the test against the current (unchanged) code; "
       "you do not see the coder's code. The test is wrong if it calls something that does not exist, "
       "computes its expected or actual value incorrectly, or contradicts the instruction. Use this check: "
       "behavior that the instruction does not change must already pass on the current code, so if an "
       "assertion about unchanged behavior fails on the current code, that test or a helper it uses is "
       "wrong. Decide from "
       "this evidence and the instruction. If the test is correct, reply with the single word KEEP. If it "
       "is wrong, reply with only the corrected deftest (same name). Never weaken a test just to make it "
       "easier to pass. No prose, no Markdown code fences."))

(defn run-coder [task form spec temp rounds]
  (let [{new "NEW TESTS" upd "UPDATED TESTS"} (split-sections spec)
        updates (if (str/blank? upd) {} (apply-test-updates task upd))]
    (assoc (fix-loop (coder-msgs task form spec) temp rounds
                     #(edit-problem-2 task % new updates) "Reply with the complete corrected form.")
           :msgs (coder-msgs task form spec))))

(defn form-name
  "Name of a top-level def-like or deftest form node, or nil."
  [nd]
  (or (def-name nd)
      (when (= :list (n/tag nd))
        (let [[op nm] (non-ws nd)] (when (and op nm (= "deftest" (n/string op))) (n/string nm))))))

(defn named-forms [s]
  (try (vec (for [nd (non-ws (rp/parse-string-all s)) :let [nm (form-name nd)] :when nm] {:name nm :str (n/string nd)}))
       (catch Exception _ nil)))

(defn replace-named
  "s with the top-level form called name replaced by new-str, or nil if there is none."
  [s name new-str]
  (when-let [zl (z/find (z/of-string s) z/right #(= name (form-name (z/node %))))]
    (z/root-string (z/replace zl (rp/parse-string new-str)))))

(defn tests-on-reference
  "Do the spec's new tests (and updated repo tests) pass on the reference solution?"
  [task spec]
  (let [{new "NEW TESTS" upd "UPDATED TESTS"} (split-sections spec)
        ref (reference-form task)
        updates (if (str/blank? upd) {} (apply-test-updates task upd))
        own (green? (tdd-run task ref new))
        suite (when-not (empty? updates)
                (let [after (behavior task ref updates) base (:tests (baseline-behavior task))]
                  (<= (+ (:fail (:tests after) 0) (:error (:tests after) 0)) (+ (:fail base 0) (:error base 0)))))]
    {:new-tests-pass-ref? own :updated-tests-pass-ref? suite}))

(defn dispute-round
  "Coder c failed on tests: ask it for a dispute; if it names a form in the tests, a fresh spec writer
  judges it blind (no coder code). Returns {:dispute ... :judge ... :spec2 new-spec-or-nil}."
  [task form spec c temp kept]
  (let [msgs (conj (:msgs c) {:role "assistant" :content (:content c)}
                   {:role "user" :content (str (:text (:problem c)) "\n\nYou could not make the tests pass. Tests can "
                                               "be wrong too, including helper functions they use. Check the failing "
                                               "assertion: does its expected value, and the way the test computes the "
                                               "actual value, follow from the instruction and the specification? Explain "
                                               "in at most 6 lines. Then end with a final line, either: DISPUTE <name of "
                                               "the deftest or helper>: <one-sentence reason> or: NO DISPUTE"
                                               (when (seq kept)
                                                 (str "\nAlready judged correct, do not dispute again: " (str/join ", " kept))))})
        res (call-model {:model orig :temperature temp :max_tokens 800
                         :chat_template_kwargs {:enable_thinking false} :messages msgs})
        [_ nm reason] (last (re-seq #"(?m)^\W*DISPUTE\s+`?([^\s:`]+)`?:\s*(.*)$" (str (:content res))))
        {sig "SIGNATURE" new "NEW TESTS" upd "UPDATED TESTS"} (split-sections spec)
        disputed-str (when nm (some #(when (= nm (:name %)) (:str %)) (named-forms (str new "\n\n" upd))))
        dispute {:dispute-reply (:content res) :disputed nm :reason reason :disputed-found? (boolean disputed-str)
                 :dispute-tokens (:completion-tokens res) :dispute-wall-ms (:wall-ms res)}]
    (if-not disputed-str
      {:dispute dispute}
      (let [judge-problem (fn [reply]
                            (when-not (str/starts-with? (str/trim reply) "KEEP")
                              (let [syntax (remove #(#{:unresolved-symbol :unresolved-namespace} (:type %))
                                                   (kondo-errors reply "test/judge_reply.clj"))
                                    fs (named-forms reply)]
                                (cond
                                  (seq syntax) (str "clj-kondo reports errors in your reply:\n"
                                                    (str/join "\n" (for [e syntax] (str "- " (:row e) ":" (:col e) " " (:message e)))))
                                  (not= [nm] (mapv :name fs)) (str "Reply with exactly one form named " nm ".")))))
            ;; evidence that does not involve the coder's code: the tests on the current code
            evidence (let [o (tdd-run task nil new)] (short-paths task (or (:out o) (:error o) "(no output)")))
            j (fix-loop [{:role "system" :content judge-prompt}
                         {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)
                                                                    "\n\nSpecification:\n" sig
                                                                    "\n\nAll tests:\n" new
                                                                    "\n\nDisputed form: " nm
                                                                    "\n\nCoder's claim: " reason
                                                                    "\n\nOutput of the tests on the current code:\n" evidence))}]
                        temp 2 judge-problem "Fix only the syntax and reply with your complete corrected form.")
            reply (:content j)
            keep? (str/starts-with? (str/trim reply) "KEEP")
            fixed (when-not keep? (first (named-forms reply)))
            spec2 (when (and fixed (= nm (:name fixed)))
                    (let [new2 (or (replace-named new nm (:str fixed)) new)
                          upd2 (if (str/blank? upd) upd (or (replace-named upd nm (:str fixed)) upd))]
                      (str ";; == SIGNATURE\n" sig "\n;; == NEW TESTS\n" new2 "\n;; == UPDATED TESTS\n" upd2)))
            ;; a corrected test set must still be valid and still fail on the current code
            spec2-problem (when spec2 (spec-problem task spec2))
            ;; ground truth (harness only): did the disputed form make a test fail on the reference?
            wrong? (let [ref (reference-form task)]
                     (and (not (green? (tdd-run task ref new)))
                          (some? spec2)
                          (> (get-in (tdd-run task ref new) [:tests :fail] 0)
                             (get-in (tdd-run task ref (get (split-sections spec2) "NEW TESTS")) [:tests :fail] 0))))]
        {:dispute dispute
         :judge {:judge-reply reply :judge-keep? keep? :judge-rounds (:rounds j) :judge-tokens (:tokens j) :judge-wall-ms (:wall-ms j)
                 :test-changed? (boolean (and spec2 (nil? spec2-problem))) :spec2-problem spec2-problem
                 :fix-reduced-ref-failures? (boolean wrong?)}
         :spec2 (when (and spec2 (nil? spec2-problem)) spec2)}))))

(defn implement-with-disputes
  "Coder on spec (3 rounds), then up to 2 dispute rounds. Returns [final-coder spec-final rounds]."
  [task form spec temp]
  ;; coder, then up to 2 dispute rounds (each: dispute, blind judge, coder again if a test changed)
  (loop [c (run-coder task form spec temp 3) spec spec rounds [] k 0 kept []]
    (if (and (< k 2) (#{:tests :suite} (:kind (:problem c))))
      (let [d (dispute-round task form spec c temp kept)
            c2 (when (:spec2 d) (run-coder task form (:spec2 d) temp 3))
            ;; a coder run is only counted once: after a KEEP the same run is disputed again
            new-run? (not (:kept-run? c))
            rounds (conj rounds (merge (when new-run? {:coder-rounds (:rounds c) :coder-log (:log c) :coder-tokens (:tokens c) :coder-wall-ms (:wall-ms c)})
                                       (dissoc (:dispute d) :dispute-reply)
                                       (:judge d)))]
        (cond
          c2 (recur c2 (:spec2 d) rounds (inc k) kept)
          (get-in d [:judge :judge-keep?]) (recur (assoc c :kept-run? true) spec rounds (inc k) (conj kept (get-in d [:dispute :disputed])))
          :else [c spec rounds]))
      [c spec (conj rounds (merge {:final true}
                                   (when-not (:kept-run? c)
                                     {:coder-rounds (:rounds c) :coder-log (:log c) :coder-tokens (:tokens c) :coder-wall-ms (:wall-ms c)})))])))

(defn run-t2 [task temp]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        rel (related-tests task)
        spec-user (user-msg task (str "Form:\n" form
                                      "\n\nExisting tests that exercise it:\n"
                                      (if (seq rel) (str/join "\n\n" (map #(str ";; " (:file %) "\n" (:str %)) rel)) "(none)")
                                      "\n\nInstruction: " (:instruction task)))
        sp (fix-loop [{:role "system" :content (spec-prompt task)} {:role "user" :content spec-user}]
                     temp 2 #(spec-problem task %) "Reply with the complete corrected three sections.")
        spec (:content sp)
        base {:spec-content spec :spec-ok? (nil? (:problem sp)) :spec-rounds (:rounds sp) :spec-log (:log sp)
              :spec-problem (some-> (:problem sp) (subs 0 (min 300 (count (:problem sp)))))
              :related-tests (mapv :name rel)
              :n-updated-tests (count (deftests-in (get (split-sections spec) "UPDATED TESTS" "")))}]
    (if (:problem sp)
      (merge base {:returned? false :abstain :no-valid-spec :completion-tokens (:tokens sp) :wall-ms (:wall-ms sp)})
      (let [ref1 (try (tests-on-reference task spec) (catch Exception ex {:ref-error (ex-message ex)}))
            ;; coder, then up to 2 dispute rounds (each: dispute, blind judge, coder again if a test changed)
            [final spec-final rounds]
            (implement-with-disputes task form spec temp)
            returned? (nil? (:problem final))
            an (analyze (:content final) (:var task))
            hidden (when (:parses? an) (run-check task (:form-str an)))
            ref2 (when (not= spec spec-final)
                   (try (set/rename-keys (tests-on-reference task spec-final)
                                         {:new-tests-pass-ref? :final-new-tests-pass-ref?
                                          :updated-tests-pass-ref? :final-updated-tests-pass-ref?})
                        (catch Exception ex {:ref2-error (ex-message ex)})))
            sum (fn [k] (reduce + (keep k rounds)))
            tok (+ (:tokens sp) (sum :coder-tokens) (sum :dispute-tokens) (sum :judge-tokens))
            wall (+ (:wall-ms sp) (sum :coder-wall-ms) (sum :dispute-wall-ms) (sum :judge-wall-ms))]
        (merge base ref1 ref2 (dissoc an :form-str)
               {:content (:content final) :returned? returned? :spec-final (when (not= spec spec-final) spec-final)
                :abstain (when-not returned? (keyword (str "edit-" (name (or (:kind (:problem final)) :unknown)))))
                :rounds rounds :n-disputes (count (filter :disputed rounds))
                :n-test-changes (count (filter :test-changed? rounds))
                :completion-tokens tok :wall-ms wall}
               (select-keys hidden [:evals? :check-pass? :asserts :tests])
               (when-let [x (:error hidden)] {:check-error x}))))))

;; ---------------------------------------------------------------------------
;; variants T3 and T4: the spec writer writes acceptance criteria in prose only; the coder writes
;; the tests. Both keep the spec writer away from implementation code.
;;  T4 (contract first): the coder proposes a signature and [expression expected] examples before
;;      any code exists; the spec writer approves or sends it back; the harness turns the approved
;;      examples into tests the coder cannot change; then the coder implements, with the T2
;;      dispute step for examples that prove wrong.
;;  T3 (review after): the coder writes code and tests together until green; the spec writer then
;;      reviews the tests (and their output on the current code), never the code.

(defn criteria-prompt [_task]
  (str "You are the specification writer for a change to a Clojure function. You do not write code "
       "or tests. You receive a namespace header, the current form, the existing tests that exercise "
       "it, and the instruction. Write acceptance criteria for the change: a numbered list of short, "
       "checkable statements in plain language. Cover what must change, which existing behavior must "
       "stay the same, boundary cases and invalid inputs. Where the instruction is ambiguous, decide "
       "and say which reading you chose. Do not add requirements beyond the instruction. Reply with "
       "only the numbered list."))

(defn criteria-problem [reply]
  (when-not (re-find #"(?m)^\s*1[.)]" (str reply)) "Reply with a numbered list (1. 2. 3. ...)."))

(defn write-criteria [task form rel temp]
  (fix-loop [{:role "system" :content (criteria-prompt task)}
             {:role "user" :content (user-msg task (str "Form:\n" form
                                                        "\n\nExisting tests that exercise it:\n"
                                                        (if (seq rel) (str/join "\n\n" (map #(str ";; " (:file %) "\n" (:str %)) rel)) "(none)")
                                                        "\n\nInstruction: " (:instruction task)))}]
            temp 1 criteria-problem "Reply with only the numbered list."))

;; --- T4 contract -----------------------------------------------------------

(def contract-helpers
  (str "(defn- throws-data [f]\n"
       "  (try (f) :no-exception\n"
       "       (catch Throwable e (or (ex-data e) {:exception (str (type e))}))))\n\n"
       "(defn- submap? [m x] (and (map? x) (every? (fn [[k v]] (= v (get x k))) m)))"))

(defn parse-examples
  "[{:expr str :expected str}] from the EXAMPLES section, or a problem string."
  [s]
  (try
    (let [nodes (non-ws (rp/parse-string-all (or s "")))]
      (cond
        (empty? nodes) "The EXAMPLES section is empty."
        :else
        (or (some (fn [[i nd]]
                    (when-not (and (= :vector (n/tag nd)) (= 2 (count (non-ws nd))))
                      (str "Example " (inc i) " is not a vector [expression expected]: " (n/string nd))))
                  (map-indexed vector nodes))
            (vec (for [nd nodes :let [[ex ep] (non-ws nd)]] {:expr (n/string ex) :expected (n/string ep)})))))
    (catch Exception ex (str "The EXAMPLES section does not parse: " (ex-message ex)))))

(defn example-test [i {:keys [expr expected]}]
  (let [nm (format "contract-%02d" (inc i))
        ep (try (rp/parse-string expected) (catch Exception _ nil))
        throws? (and ep (= :list (n/tag ep)) (= "throws" (some-> (first (non-ws ep)) n/string)))
        m (when throws? (some-> (second (non-ws ep)) n/string))]
    (cond
      (and throws? m) (str "(deftest " nm "\n  (is (submap? " m " (throws-data (fn [] " expr ")))))")
      throws?         (str "(deftest " nm "\n  (is (not= :no-exception (throws-data (fn [] " expr ")))))")
      :else           (str "(deftest " nm "\n  (is (= " expected "\n         " expr ")))"))))

(defn contract-tests [examples]
  (str contract-helpers "\n\n" (str/join "\n\n" (map-indexed example-test examples))))

(defn contract-prompt [task]
  (str "You are the coder for a change to a Clojure function. Before you write any code, you propose a "
       "contract that the specification writer must approve. You receive a namespace header, the current "
       "form, the existing tests that exercise it, the instruction, and the specification writer's "
       "acceptance criteria. Reply in exactly these three sections, in this order:\n\n"
       ";; == SIGNATURE\n"
       "Comment lines (each starting with ;;): name, every arity, each parameter with its type and allowed "
       "values, what happens on invalid input (exception, ex-data keys), the return type and values.\n\n"
       ";; == EXAMPLES\n"
       "One EDN vector per line: [expression expected]. The expression calls the function with concrete "
       "inputs (it may use let for setup); call private functions through their var, e.g. (#'"
       (target-ns task) "/some-fn args). expected is the literal expected value, or (throws {:key value}) "
       "when the call must throw ex-info whose ex-data contains these entries, or (throws) for any "
       "exception. Cover every acceptance criterion, including boundaries and behavior that must not "
       "change. At least one example must fail on the current code. Work the expected values out "
       "carefully: the examples become tests that you cannot change later. The expressions run in this "
       "namespace:\n" (tdd-ns-form task) "\n\n"
       ";; == UPDATED TESTS\n"
       "Complete replacements (same deftest names) for existing tests whose assertions check old behavior "
       "that the instruction deliberately changes. Leave the section empty if there are none.\n\n"
       "No prose outside the sections, no Markdown code fences."))

(defn current-code-table
  "Per example: its source and what it gives on the current (unchanged) code."
  [task examples tests-str]
  (let [run (tdd-run task nil tests-str)
        chunks (->> (str/split (or (:out run) "") #"\n\n")
                    (keep (fn [c] (when-let [[_ nm] (re-find #"^(?:FAIL|ERROR) in \((contract-\d+)\)" c)] [nm c])))
                    (reduce (fn [m [k v]] (update m k #(if % % v))) {}))]
    (if-not (:loads? run)
      (str "(the examples do not load: " (short-paths task (:error run)) ")")
      (str/join "\n\n"
                (for [[i e] (map-indexed vector examples)
                      :let [nm (format "contract-%02d" (inc i))
                            c (some->> (get chunks nm) (short-paths task) str/split-lines (drop 1) (take 6) (str/join "\n"))]]
                  (str "Example " (inc i) ": [" (:expr e) " " (:expected e) "]\n  on the current code: "
                       (if c (str "FAILS\n" c) "passes")))))))

(defn contract-mech-problem
  "Mechanical problems with a contract reply, or nil. Returns {:problem str} or {:ok {...}}."
  [task reply]
  (let [{sig "SIGNATURE" ex "EXAMPLES" upd "UPDATED TESTS"} (split-sections reply)]
    (if (or (nil? sig) (nil? ex) (nil? upd))
      {:problem "Your reply must have the three sections ;; == SIGNATURE, ;; == EXAMPLES and ;; == UPDATED TESTS."}
      (let [examples (parse-examples ex)]
        (if (string? examples)
          {:problem examples}
          (let [tests (contract-tests examples)
                lint (->> (kondo-errors (str (tdd-ns-form task) "\n\n" tests) (str dev-dir "/" (:repo task) "/" tdd-file))
                          (remove #(= :unresolved-namespace (:type %))))
                lines (vec (str/split-lines (str (tdd-ns-form task) "\n\n" tests)))
                updates (when-not (str/blank? upd) (try (apply-test-updates task upd) (catch Exception e (ex-message e))))]
            (cond
              (str/blank? sig) {:problem "The SIGNATURE section is empty."}
              (seq lint) {:problem (str "clj-kondo reports errors in the tests generated from your examples:\n"
                                        (str/join "\n" (for [e lint] (str "- " (:message e) " in: " (str/trim (get lines (dec (:row e)) ""))))))}
              (string? updates) {:problem updates}
              :else
              (let [run (tdd-run task nil tests)]
                (cond
                  (not (:loads? run)) {:problem (str "The examples do not load: " (short-paths task (:error run)))}
                  (green? run) {:problem "All examples pass on the current code, so none of them tests the change."}
                  :else {:ok {:sig sig :examples examples :tests tests :upd (or upd "") :updates (or updates {})}})))))))))

(def contract-review-prompt
  (str "You are the specification writer for a change to a Clojure function; you wrote the acceptance "
       "criteria. Before writing any code, the coder proposes a contract: a signature, examples "
       "[expression expected], and replacements for existing tests. You also see what each example gives "
       "on the current, unchanged code. Check:\n"
       "1. Every expected value follows from the instruction and the criteria. Work each one out yourself.\n"
       "2. Examples of behavior that the instruction does not change must pass on the current code. If such "
       "an example fails or throws on the current code, the example itself is wrong (for example bad setup "
       "or a wrong call).\n"
       "3. Every criterion is covered by at least one example.\n"
       "4. Replaced tests change only what the instruction changes.\n"
       "If all hold, reply with the single word APPROVE. Otherwise reply REVISE on the first line, followed "
       "by a numbered list of problems: the example number or criterion, what is wrong, and the correct "
       "value if you know it. No other prose."))

(defn review-contract [task form criteria ok temp]
  (let [res (call-model {:model orig :temperature temp :max_tokens 1500
                         :chat_template_kwargs {:enable_thinking false}
                         :messages [{:role "system" :content contract-review-prompt}
                                    {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)
                                                                               "\n\nYour acceptance criteria:\n" criteria
                                                                               "\n\nProposed signature:\n" (:sig ok)
                                                                               "\n\nProposed examples and their result on the current code:\n"
                                                                               (current-code-table task (:examples ok) (:tests ok))
                                                                               "\n\nProposed replacements for existing tests:\n"
                                                                               (if (str/blank? (:upd ok)) "(none)" (:upd ok))))}]})
        reply (str/trim (str (:content res)))]
    {:approve? (boolean (re-find #"^APPROVE\b" reply)) :reply reply
     :tokens (or (:completion-tokens res) 0) :wall-ms (or (:wall-ms res) 0)}))

(defn run-t4 [task temp & [repair]]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        rel (related-tests task)
        cr (write-criteria task form rel temp)
        criteria (:content cr)
        reviews (atom [])
        last-ok (atom nil)
        problem (fn [reply]
                  (let [m (contract-mech-problem task reply)]
                    (if-let [p (:problem m)]
                      p
                      (let [rv (review-contract task form criteria (:ok m) temp)]
                        (reset! last-ok (:ok m))
                        (swap! reviews conj (update rv :reply #(subs % 0 (min 800 (count %)))))
                        (when-not (:approve? rv)
                          (str "The specification writer asks for changes:\n" (:reply rv)))))))
        ct (fix-loop [{:role "system" :content (contract-prompt task)}
                      {:role "user" :content (user-msg task (str "Form:\n" form
                                                                 "\n\nExisting tests that exercise it:\n"
                                                                 (if (seq rel) (str/join "\n\n" (map #(str ";; " (:file %) "\n" (:str %)) rel)) "(none)")
                                                                 "\n\nInstruction: " (:instruction task)
                                                                 "\n\nAcceptance criteria:\n" criteria))}]
                     temp 3 problem "Reply with the complete revised three sections."
                     {:repair repair :repair-request "Fix only these errors and change nothing else. Reply with the complete three sections."})
        approved? (nil? (:problem ct))
        ok @last-ok
        tok0 (+ (:tokens cr) (:tokens ct) (reduce + (map :tokens @reviews)))
        wall0 (+ (:wall-ms cr) (:wall-ms ct) (reduce + (map :wall-ms @reviews)))
        base {:criteria criteria :contract-content (:content ct) :contract-approved? approved?
              :contract-rounds (:rounds ct) :contract-repair-rounds (:repair-rounds ct) :contract-log (:log ct) :reviews @reviews
              :n-reviews (count @reviews) :n-approvals (count (filter :approve? @reviews))
              :n-examples (when (and approved? ok) (count (:examples ok)))
              :related-tests (mapv :name rel)}]
    (if-not (and approved? ok)
      (merge base {:returned? false :abstain :no-contract
                   :contract-problem (some-> (:problem ct) (subs 0 (min 300 (count (:problem ct)))))
                   :completion-tokens tok0 :wall-ms wall0})
      (let [spec (str ";; == SIGNATURE\n" criteria "\n\n" (:sig ok)
                      "\n;; == NEW TESTS\n" (:tests ok) "\n;; == UPDATED TESTS\n" (:upd ok))
            ref1 (try (set/rename-keys (tests-on-reference task spec)
                                       {:new-tests-pass-ref? :contract-pass-ref?})
                      (catch Exception ex {:ref-error (ex-message ex)}))
            [final spec-final rounds] (implement-with-disputes task form spec temp)
            returned? (nil? (:problem final))
            an (analyze (:content final) (:var task))
            hidden (when (:parses? an) (run-check task (:form-str an)))
            ref2 (when (not= spec spec-final)
                   (try (set/rename-keys (tests-on-reference task spec-final)
                                         {:new-tests-pass-ref? :final-contract-pass-ref?
                                          :updated-tests-pass-ref? :final-updated-tests-pass-ref?})
                        (catch Exception ex {:ref2-error (ex-message ex)})))
            sum (fn [k] (reduce + (keep k rounds)))]
        (merge base ref1 ref2 (dissoc an :form-str)
               {:content (:content final) :returned? returned? :spec-final (when (not= spec spec-final) spec-final)
                :abstain (when-not returned? (keyword (str "edit-" (name (or (:kind (:problem final)) :unknown)))))
                :rounds rounds :n-disputes (count (filter :disputed rounds))
                :n-test-changes (count (filter :test-changed? rounds))
                :completion-tokens (+ tok0 (sum :coder-tokens) (sum :dispute-tokens) (sum :judge-tokens))
                :wall-ms (+ wall0 (sum :coder-wall-ms) (sum :dispute-wall-ms) (sum :judge-wall-ms))}
               (select-keys hidden [:evals? :check-pass? :asserts :tests])
               (when-let [x (:error hidden)] {:check-error x}))))))

;; --- T3 review after -------------------------------------------------------

(defn t3-prompt [task]
  (str "You are the coder for a change to a Clojure function. You receive a namespace header, the current "
       "form, the existing tests that exercise it, the instruction, and the specification writer's "
       "acceptance criteria. Write the change and the tests for it. Reply in exactly these three sections, "
       "in this order:\n\n"
       ";; == CODE\n"
       "Exactly one top-level form: the complete replacement for the given form. Keep the same def name "
       "and the reader conditionals (#?) for every platform.\n\n"
       ";; == TESTS\n"
       "deftest forms that pass only once the change is made; they must fail on the current code. Cover "
       "every acceptance criterion with concrete inputs and expected outputs. They go in this namespace:\n"
       (tdd-ns-form task) "\n"
       "Call private functions through their var, e.g. (#'" (target-ns task) "/some-fn args).\n\n"
       ";; == UPDATED TESTS\n"
       "Complete replacements (same deftest names) for existing tests whose assertions check old behavior "
       "that the instruction deliberately changes. Leave the section empty if there are none.\n\n"
       "The specification writer reviews your tests, not your code. No prose outside the sections, no "
       "Markdown code fences."))

(def tests-review-prompt
  (str "You are the specification writer for a change to a Clojure function; you wrote the acceptance "
       "criteria. The coder has changed the function and written tests; all of them pass on the new code. "
       "You do not see the new code. You see the tests, the replacements for existing tests, and what the "
       "new tests give on the current, unchanged code. Check:\n"
       "1. Every expected value in the tests follows from the instruction and the criteria. Work each one "
       "out yourself.\n"
       "2. Every criterion is tested; tests are not so weak that wrong code would pass them.\n"
       "3. Assertions about behavior the instruction does not change must also pass on the current code.\n"
       "4. Replaced tests change only what the instruction changes.\n"
       "If all hold, reply with the single word APPROVE. Otherwise reply REVISE on the first line, followed "
       "by a numbered list of problems: the test, what is wrong, and the correct value if you know it. No "
       "other prose."))

(defn run-t3 [task temp & [repair]]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        rel (related-tests task)
        cr (write-criteria task form rel temp)
        criteria (:content cr)
        reviews (atom [])
        problem (fn [reply]
                  (let [{code "CODE" tests "TESTS" upd "UPDATED TESTS"} (split-sections reply)
                        spec-like (str ";; == SIGNATURE\n(criteria)\n;; == NEW TESTS\n" tests "\n;; == UPDATED TESTS\n" upd)]
                    (cond
                      (or (nil? code) (nil? tests) (nil? upd))
                      "Your reply must have the three sections ;; == CODE, ;; == TESTS and ;; == UPDATED TESTS."
                      (str/blank? code) "The CODE section is empty."
                      :else
                      (if-let [p (spec-problem task spec-like)]
                        (str/replace p "NEW TESTS" "TESTS")
                        (let [updates (if (str/blank? upd) {} (apply-test-updates task upd))]
                          (if-let [p (edit-problem-2 task code tests updates)]
                            p
                            (let [evidence (let [o (tdd-run task nil tests)] (short-paths task (or (:out o) (:error o) "")))
                                  res (call-model {:model orig :temperature temp :max_tokens 1500
                                                   :chat_template_kwargs {:enable_thinking false}
                                                   :messages [{:role "system" :content tests-review-prompt}
                                                              {:role "user" :content (user-msg task (str "Form (current code):\n" form
                                                                                                         "\n\nInstruction: " (:instruction task)
                                                                                                         "\n\nYour acceptance criteria:\n" criteria
                                                                                                         "\n\nThe coder's tests:\n" tests
                                                                                                         "\n\nReplacements for existing tests:\n"
                                                                                                         (if (str/blank? upd) "(none)" upd)
                                                                                                         "\n\nOutput of the coder's tests on the current code:\n"
                                                                                                         (subs evidence 0 (min 6000 (count evidence)))))}]})
                                  reply (str/trim (str (:content res)))
                                  approve? (boolean (re-find #"^APPROVE\b" reply))]
                              (swap! reviews conj {:approve? approve? :tokens (or (:completion-tokens res) 0) :wall-ms (or (:wall-ms res) 0)})
                              (when-not approve?
                                {:kind :review :text (str "The specification writer reviewed your tests and asks for changes:\n" reply)}))))))))
        c (fix-loop [{:role "system" :content (t3-prompt task)}
                     {:role "user" :content (user-msg task (str "Form:\n" form
                                                                "\n\nExisting tests that exercise it:\n"
                                                                (if (seq rel) (str/join "\n\n" (map #(str ";; " (:file %) "\n" (:str %)) rel)) "(none)")
                                                                "\n\nInstruction: " (:instruction task)
                                                                "\n\nAcceptance criteria:\n" criteria))}]
                    temp 4 problem "Reply with the complete revised three sections."
                    {:repair repair :repair-request "Fix only these errors and change nothing else. Reply with the complete three sections."})
        {code "CODE" tests "TESTS" upd "UPDATED TESTS"} (split-sections (:content c))
        returned? (nil? (:problem c))
        an (analyze (or code "") (:var task))
        hidden (when (:parses? an) (run-check task (:form-str an)))
        ref (when (and returned? tests)
              (try (tests-on-reference task (str ";; == SIGNATURE\nx\n;; == NEW TESTS\n" tests "\n;; == UPDATED TESTS\n" upd))
                   (catch Exception ex {:ref-error (ex-message ex)})))
        rv @reviews]
    (merge {:criteria criteria :reply (:content c) :content code :returned? returned?
            :abstain (when-not returned?
                       (let [p (:problem c)] (cond (map? p) (keyword (str "edit-" (name (:kind p)))) :else :tests-or-format)))
            :problem-text (let [p (:problem c) t (if (map? p) (:text p) (str p))] (when p (subs t 0 (min 300 (count t)))))
            :coder-rounds (:rounds c) :repair-rounds (:repair-rounds c) :coder-log (:log c)
            :reviews rv :n-reviews (count rv) :n-approvals (count (filter :approve? rv))
            :related-tests (mapv :name rel)
            :completion-tokens (+ (:tokens cr) (:tokens c) (reduce + (map :tokens rv)))
            :wall-ms (+ (:wall-ms cr) (:wall-ms c) (reduce + (map :wall-ms rv)))}
           ref (dissoc an :form-str)
           (select-keys hidden [:evals? :check-pass? :asserts :tests])
           (when-let [x (:error hidden)] {:check-error x}))))

;; ---------------------------------------------------------------------------
;; variant T5: code first, tests after. The spec writer writes acceptance criteria; the coder
;; iterates to code that lints and loads; then it writes example calls per criterion (inputs only,
;; no expected values). The harness runs them on the old and the new code and records the results.
;; The spec writer reviews that before/after table, plus existing repo tests that now fail, against
;; the criteria (never the code), and approves or sends it back with reasons.

(def observe-marker :observe-marker)

(declare parse-observe-examples*)

(defn parse-observe-examples
  "[{:crit str :expr str}] from one [criterion expression] vector per line, or a problem string.
  A reply cut off at the token limit keeps its complete examples; at most 25 are used."
  [s]
  (let [r (parse-observe-examples* s)]
    (if (vector? r)
      (vec (take 25 r))
      (or (some (fn [n] (let [lines (str/split-lines (or s ""))
                              r2 (when (< n (count lines)) (parse-observe-examples* (str/join "\n" (drop-last n lines))))]
                          (when (and (vector? r2) (seq r2)) (vec (take 25 r2)))))
                (range 1 40))
          r))))

(defn parse-observe-examples*
  [s]
  (try
    (let [nodes (non-ws (rp/parse-string-all (or s "")))]
      (if (empty? nodes)
        "Your reply contains no examples."
        (or (some (fn [[i nd]]
                    (when-not (and (= :vector (n/tag nd)) (= 2 (count (non-ws nd))))
                      (str "Example " (inc i) " is not a vector [criterion-number expression]: " (n/string nd))))
                  (map-indexed vector nodes))
            (vec (for [nd nodes :let [[c ex] (non-ws nd)]] {:crit (n/string c) :expr (n/string ex)})))))
    (catch Exception ex (str "Your reply does not parse: " (ex-message ex)))))

(def obs-out "t5-obs-out.edn")

(defn observe-tests
  "One deftest that runs every example in its own try and writes the printed results to a file
  (clojure.test output is capped, so results are not read from it)."
  [examples]
  (str "(deftest observe-run\n"
       "  (let [run (fn [f] (try (pr-str (f))\n"
       "                         (catch Throwable e (str \"throws \" (.getName (class e)) \": \" (ex-message e)\n"
       "                                                 (some->> (ex-data e) pr-str (str \" \"))))))]\n"
       "    (spit \"" obs-out "\" (pr-str [" (str/join "\n" (map #(str "(run (fn [] " (:expr %) "))") examples)) "]))\n"
       "    (is true)))"))

(defn observe
  "Run the examples against form-str (nil = current code). Returns {:loads? :error :results {i str}}."
  [task form-str examples]
  (let [f (str work-dir "/" (:repo task) "/" obs-out)
        _ (fs/delete-if-exists f)
        run (tdd-run task form-str (observe-tests examples))
        rs (when (fs/exists? f) (try (edn/read-string (slurp f)) (catch Exception _ nil)))]
    (if (and (:loads? run) (vector? rs) (= (count rs) (count examples)))
      {:loads? true
       :results (into {} (for [[i r] (map-indexed vector rs)]
                           [(inc i) (let [s (short-paths task r)] (if (> (count s) 400) (str (subs s 0 400) "…") s))]))}
      {:loads? false :error (let [e (short-paths task (str (or (:error run) (:out run) "no results written")))]
                              (subs e 0 (min 600 (count e))))})))

(defn t5-examples-prompt [task]
  (str "You have changed a Clojure function. Now show its behavior to the specification writer, who "
       "checks it against the acceptance criteria but never sees your code. For each criterion write 1 "
       "to 3 example calls with concrete inputs that show whether the criterion holds, including "
       "boundaries and behavior that must stay the same; at most 20 examples in total. The harness runs every call on the old and on "
       "the new code and shows both results. Reply with one EDN vector per line: "
       "[criterion-number expression]. The expression may use let for setup; call private functions "
       "through their var, e.g. (#'" (target-ns task) "/some-fn args). Do not write expected values. "
       "No prose, no Markdown code fences. The expressions run in this namespace:\n" (tdd-ns-form task)))

(def t5-review-prompt
  (str "You are the specification writer for a change to a Clojure function; you wrote the acceptance "
       "criteria. The coder has changed the function. You do not see the code. You see example calls "
       "chosen by the coder, each with the criterion it demonstrates and its result on the old and on the "
       "new code, and any existing repository tests that fail after the change. Check:\n"
       "1. Every new result is what the instruction and the criteria require. Work each one out yourself.\n"
       "2. Behavior that the instruction does not change has the same result before and after.\n"
       "3. Every criterion is demonstrated by at least one example; an example that does not actually "
       "show the criterion counts as missing.\n"
       "4. Every failing existing test checks old behavior that the instruction deliberately changes; any "
       "other failure is a regression.\n"
       "If all hold, reply with the single word APPROVE. Otherwise reply REVISE on the first line, followed "
       "by a numbered list of problems: the example, criterion or test, what is wrong, and what the result "
       "should be. No other prose."))

;; --- T5 options: old vs new on generated inputs (:diff), blind prediction before the reveal (:predict)

(def diff-out "t5-diff-out.edn")

(defn diff-test-str [call inputs]
  (str "(deftest diff-run\n  (let [f " call "\n        ins (vec (take 300 " inputs "))\n"
       "        res (mapv (fn [in] (try (pr-str (f in)) (catch Throwable e (str \"throws \" (or (some-> (ex-data e) pr-str) (str (.getName (class e)) \": \" (ex-message e))))))) ins)]\n"
       "    (spit \"" diff-out "\" (pr-str {:inputs (mapv pr-str ins) :results res}))\n    (is true)))"))

(defn diff-run
  "Run the generated inputs through form-str (nil = current code). {:inputs [str] :results [str]} or {:error str}."
  [task form-str gen]
  (let [f (str work-dir "/" (:repo task) "/" diff-out)
        _ (fs/delete-if-exists f)
        run (tdd-run task form-str (diff-test-str (:call gen) (:inputs gen)))]
    (if (and (:loads? run) (fs/exists? f))
      (try (edn/read-string (slurp f)) (catch Exception ex {:error (ex-message ex)}))
      {:error (short-paths task (str (or (:error run) (:out run) "no output")))})))

(defn diff-gen-prompt [task]
  (str "You are the specification writer for a change to a Clojure function. Before any code is written, "
       "write inputs for a regression comparison: the harness runs the old and the new version of the "
       "function on every input and lists the inputs whose result changed. Include inputs the instruction "
       "should change and many that it should not: all relevant types, boundaries, nil, empty values. Reply "
       "in exactly two sections:\n\n"
       ";; == CALL\n"
       "A Clojure function of one argument that calls the changed function with that input, e.g. "
       "(fn [[a b]] (f a b)). Call private functions through their var, e.g. (#'" (target-ns task) "/some-fn args).\n\n"
       ";; == INPUTS\n"
       "One Clojure expression that returns a collection of 50 to 300 inputs, e.g. (for [a [...] b [...]] [a b]).\n\n"
       "They run in this namespace:\n" (tdd-ns-form task) "\nNo prose, no Markdown code fences."))

(defn write-diff-gen [task form criteria temp repair]
  (let [ok (atom nil)
        g (fix-loop [{:role "system" :content (diff-gen-prompt task)}
                     {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)
                                                                "\n\nYour acceptance criteria:\n" criteria))}]
                    temp 1
                    (fn [reply]
                      (let [{call "CALL" inputs "INPUTS"} (split-sections reply)]
                        (if (or (str/blank? call) (str/blank? inputs))
                          "Your reply must have the two sections ;; == CALL and ;; == INPUTS."
                          (let [gen {:call call :inputs inputs}
                                lint (->> (kondo-errors (str (tdd-ns-form task) "\n\n" (diff-test-str call inputs))
                                                        (str dev-dir "/" (:repo task) "/" tdd-file))
                                          (remove #(= :unresolved-namespace (:type %))))]
                            (if (seq lint)
                              (str "clj-kondo reports errors in your sections:\n" (str/join "\n" (map #(str "- " (:message %)) lint)))
                              (let [r (diff-run task nil gen)]
                                (cond
                                  (:error r) (str "Running your inputs on the current code fails: " (subs (:error r) 0 (min 600 (count (:error r)))))
                                  (< (count (:inputs r)) 20) (str "Only " (count (:inputs r)) " inputs; write at least 50.")
                                  :else (do (reset! ok (assoc gen :old r)) nil))))))))
                    "Reply with the complete corrected two sections."
                    {:repair repair :repair-request "Fix only these errors and change nothing else. Reply with the complete two sections."})]
    {:gen (when-not (:problem g) @ok) :tokens (:tokens g) :wall-ms (:wall-ms g)
     :problem (some-> (:problem g) str (subs 0 (min 300 (count (str (:problem g))))))}))

(defn diff-report [task code gen]
  (let [new (diff-run task code gen)
        old (:old gen)
        cut #(let [s (str %)] (if (> (count s) 160) (str (subs s 0 160) "…") s))
        ;; identity hashes in #object prints differ between runs; compare without them
        norm (fn [r] (mapv #(str/replace (str %) #"(#object\[\S+) 0x[0-9a-f]+ " "$1 ") r))
        old (update old :results norm)
        new (if (:error new) new (update new :results norm))]
    (if (:error new)
      {:text (str "Regression comparison: running the inputs on the new code fails: " (cut (:error new))) :n (count (:inputs old)) :changed nil}
      (let [idx (filter #(not= (get (:results old) %) (get (:results new) %)) (range (count (:inputs old))))]
        {:n (count (:inputs old)) :changed (count idx)
         :text (str "Regression comparison on " (count (:inputs old)) " inputs that you wrote before the code existed: "
                    (count idx) " changed result."
                    (when (seq idx)
                      (str "\n" (str/join "\n" (for [i (take 20 idx)]
                                                 (str "- input " (cut (get (:inputs old) i)) "\n    old: " (cut (get (:results old) i))
                                                      "\n    new: " (cut (get (:results new) i)))))
                           (when (> (count idx) 20) (str "\n(" (- (count idx) 20) " more not shown)")))))}))))

(defn predict-results
  "Blind prediction: the spec writer predicts each example's result on the new code. {i str}."
  [task form criteria es temp]
  (let [res (call-model {:model orig :temperature temp :max_tokens 2500
                         :chat_template_kwargs {:enable_thinking false}
                         :messages [{:role "system" :content
                                     (str "You are the specification writer for a change to a Clojure function; you wrote the "
                                          "acceptance criteria. The coder chose example calls. Before you see any results, predict "
                                          "what each call returns once the instruction is implemented correctly. Reply with one "
                                          "line per example: <number>: <the value as Clojure would print it, or throws>. No other prose.")}
                                    {:role "user" :content (user-msg task (str "Form (old code):\n" form "\n\nInstruction: " (:instruction task)
                                                                               "\n\nYour acceptance criteria:\n" criteria "\n\nExamples:\n"
                                                                               (str/join "\n" (map-indexed (fn [i e] (str (inc i) ": " (:expr e))) es))))}]})
        preds (into {} (for [[_ n v] (re-seq #"(?m)^\s*(\d+)\s*[:.)]\s*(.*)$" (str (:content res)))] [(parse-long n) (str/trim v)]))]
    {:preds preds :tokens (or (:completion-tokens res) 0) :wall-ms (or (:wall-ms res) 0)}))

(defn same-print? [a b]
  (let [norm #(-> (str %) str/trim (str/replace #"\s+" " ") (str/replace #"^\"(.*)\"$" "$1"))]
    (= (norm a) (norm b))))

(defn run-t5 [task temp & [repair cfg]]
  (let [src (slurp (str dev-dir "/" (:repo task) "/" (:file task)))
        form (z/string (find-target src (:var task)))
        rel (related-tests task)
        cr (write-criteria task form rel temp)
        criteria (:content cr)
        dg (when (:diff cfg) (write-diff-gen task form criteria temp repair))
        gen (:gen dg)
        code-base [{:role "system" :content system-prompt}
                   {:role "user" :content (user-msg task (str "Form:\n" form "\n\nInstruction: " (:instruction task)
                                                              "\n\nAcceptance criteria (from the specification writer):\n" criteria))}]
        path (str dev-dir "/" (:repo task) "/" (:file task))
        code-problem (fn [code]
                       (let [{:keys [src offset-line]} (splice-text task code)
                             lint (remove #((baseline-kondo task) ((juxt :type :message) %)) (kondo-errors src path))]
                         (if (seq lint)
                           {:kind :lint :text (str "clj-kondo reports errors in your form (line:col from the start of your reply):\n"
                                                   (str/join "\n" (for [e lint] (str "- " (- (:row e) offset-line) ":" (:col e) " " (:message e)))))}
                           (let [o (tdd-run task code "")]
                             (when-not (:loads? o)
                               {:kind :load :text (str "Loading the code fails: " (short-paths task (:error o)))})))))
        opts {:repair repair :repair-request "Fix only these errors and change nothing else. Reply with the complete form."}]
    (merge
     (when dg {:dg-tokens (:tokens dg) :dg-wall-ms (:wall-ms dg) :diff-gen-ok? (some? gen) :diff-gen-problem (:problem dg)
               :diff-gen (when gen (select-keys gen [:call :inputs])) :diff-gen-n (some-> gen :old :inputs count)})
     (loop [msgs code-base k 0 steps [] prev-examples nil]
      (let [c (fix-loop msgs temp 2 code-problem "Reply with the complete corrected form." opts)
            code (:content c)
            step {:code-rounds (:rounds c) :code-repair (:repair-rounds c) :code-tokens (:tokens c) :code-wall-ms (:wall-ms c)}]
        (if (:problem c)
          (let [steps (conj steps step)]
            {:criteria criteria :content code :returned? false :abstain :code-lint-or-load :steps steps})
          (let [ex (fix-loop [{:role "system" :content (t5-examples-prompt task)}
                              {:role "user" :content (user-msg task (str "Your changed form:\n" code
                                                                         "\n\nInstruction: " (:instruction task)
                                                                         "\n\nAcceptance criteria:\n" criteria
                                                                         (when prev-examples
                                                                           (str "\n\nYour examples from the previous round (keep, fix or extend them):\n" prev-examples))))}]
                             temp 1
                             (fn [reply]
                               (let [es (parse-observe-examples reply)]
                                 (cond
                                   (string? es) es
                                   :else
                                   (let [lint (->> (kondo-errors (str (tdd-ns-form task) "\n\n" (observe-tests es)) (str path "/../" tdd-file))
                                                   (remove #(#{:unresolved-namespace} (:type %))))]
                                     (when (seq lint)
                                       (str "clj-kondo reports errors in your examples:\n"
                                            (str/join "\n" (map #(str "- " (:message %)) lint))))))))
                             "Reply with the complete corrected list of examples."
                             {:repair repair :repair-request "Fix only these errors and change nothing else. Reply with the complete list."})
                es (parse-observe-examples (:content ex))
                step (merge step {:ex-rounds (:rounds ex) :ex-repair (:repair-rounds ex) :ex-tokens (:tokens ex) :ex-wall-ms (:wall-ms ex)})]
            (if (or (string? es) (:problem ex))
              {:criteria criteria :content code :returned? false :abstain :no-valid-examples :steps (conj steps step)
               :ex-problem (let [p (str (if (string? es) es (:problem ex)))] (subs p 0 (min 500 (count p))))
               :ex-reply (let [p (str (:content ex))] (subs p 0 (min 1500 (count p))))}
              (let [old (observe task nil es)
                    new (observe task code es)
                    suite (behavior task code)
                    fails (new-failures task (:test-out suite))
                    pr (when (:predict cfg) (predict-results task form criteria es temp))
                    n-mismatch (atom 0)
                    table (str/join "\n\n"
                                    (for [[i e] (map-indexed vector es) :let [j (inc i)
                                                                               nv (if (:loads? new) (get-in new [:results j]) (str "(does not run: " (:error new) ")"))
                                                                               pv (get-in pr [:preds j])]]
                                      (str "Example " j " (criterion " (:crit e) "): " (:expr e)
                                           (when pr (str "\n  you predicted: " (or pv "(no prediction)")))
                                           "\n  old code: " (if (:loads? old) (get-in old [:results j]) "(does not run)")
                                           "\n  new code: " nv
                                           (when (and pr pv (not (same-print? pv nv)))
                                             (swap! n-mismatch inc)
                                             "   <- differs from your prediction"))))
                    dr (when gen (diff-report task code gen))
                    res (call-model {:model orig :temperature temp :max_tokens 1500
                                     :chat_template_kwargs {:enable_thinking false}
                                     :messages [{:role "system" :content (str t5-review-prompt
                                                                              (when pr (str "\nFor every result marked as differing from your prediction, decide "
                                                                                            "whether your prediction or the new code is right; if the code is wrong, "
                                                                                            "it is a problem."))
                                                                              (when gen (str "\nThe regression comparison lists inputs whose result changed: every "
                                                                                             "change must be one the instruction asks for; any other change is a regression.")))}
                                                {:role "user" :content (user-msg task (str "Form (old code):\n" form
                                                                                           "\n\nInstruction: " (:instruction task)
                                                                                           "\n\nYour acceptance criteria:\n" criteria
                                                                                           "\n\nExamples and results:\n" table
                                                                                           "\n\nExisting repository tests that fail after the change:\n"
                                                                                           (if (str/blank? fails) "(none)" fails)
                                                                                           (when dr (str "\n\n" (:text dr)))))}]})
                    reply (str/trim (str (:content res)))
                    approve? (boolean (re-find #"^APPROVE\b" reply))
                    step (merge step {:n-examples (count es) :approve? approve? :review (subs reply 0 (min 800 (count reply)))
                                      :n-new-suite-failures (count (re-seq #"(?m)^(?:FAIL|ERROR) in " (or fails "")))
                                      :n-mismatch (when pr @n-mismatch) :n-predicted (when pr (count (:preds pr)))
                                      :predict-tokens (:tokens pr) :predict-wall-ms (:wall-ms pr)
                                      :diff-n (:n dr) :diff-changed (:changed dr)
                                      :review-tokens (or (:completion-tokens res) 0) :review-wall-ms (or (:wall-ms res) 0)})
                    steps (conj steps step)]
                (cond
                  approve? {:criteria criteria :content code :returned? true :steps steps :examples (:content ex) :table table}
                  (>= k 2) {:criteria criteria :content code :returned? false :abstain :not-approved :steps steps
                            :examples (:content ex) :table table}
                  :else (recur (conj code-base {:role "assistant" :content code}
                                     {:role "user" :content (str "The specification writer checked the behavior of your code "
                                                                 "(not the code itself) and asks for changes:\n" reply
                                                                 "\n\nReply with the complete corrected form.")})
                               (inc k) steps (:content ex))))))))))))

(defn run-t5* [task temp repair & [cfg]]
  (let [r (run-t5 task temp repair cfg)
        an (analyze (or (:content r) "") (:var task))
        hidden (when (:parses? an) (run-check task (:form-str an)))
        steps (:steps r)
        sum (fn [k] (reduce + (keep k steps)))]
    (merge (dissoc r :steps) (dissoc an :form-str)
           {:steps (mapv #(dissoc % :review) steps) :reviews (mapv :review steps)
            :n-reviews (count (keep :review steps)) :n-approvals (count (filter :approve? steps))
            :related-tests (mapv :name (related-tests task))
            :completion-tokens (+ (sum :code-tokens) (sum :ex-tokens) (sum :review-tokens) (sum :predict-tokens) (or (:dg-tokens r) 0))
            :wall-ms (+ (sum :code-wall-ms) (sum :ex-wall-ms) (sum :review-wall-ms) (sum :predict-wall-ms) (or (:dg-wall-ms r) 0))}
           (select-keys hidden [:evals? :check-pass? :asserts :tests])
           (when-let [x (:error hidden)] {:check-error x}))))

;; ---------------------------------------------------------------------------
;; strict judge (no model calls): hidden check AND repo suite not worse than baseline AND no new
;; clj-kondo errors (kondo lints .cljc for both platforms; the checks themselves only run :clj/:bb).

;; ---------------------------------------------------------------------------
;; variant K: the plain direct edit (A's prompt), plus a clj-kondo loop. Problems fed back: reply
;; does not parse / is not one form named like the target, or new clj-kondo errors (linted in the
;; real file). Latest attempt only; up to 2 rounds. Returned only when clean. No tests, no suite.

(defn k-problem [task content]
  (let [an (analyze content (:var task))]
    (cond
      (not (:parses? an)) {:kind :lint :text (str "Your reply does not parse as Clojure: " (:parse-error an))}
      (not (and (:single-form? an) (:name-kept? an)))
      {:kind :lint :text (str "Your reply must be exactly one form, named " (:var task) ".")}
      :else
      (let [{:keys [src offset-line]} (splice-text task (:form-str an))
            path (str dev-dir "/" (:repo task) "/" (:file task))
            errs (remove #((baseline-kondo task) ((juxt :type :message) %)) (kondo-errors src path))]
        (when (seq errs)
          {:kind :lint
           :text (str "clj-kondo reports errors in your form (line:col from the start of your reply):\n"
                      (str/join "\n" (for [e errs] (str "- " (- (:row e) offset-line) ":" (:col e) " " (:message e)))))})))))

(defn run-k [task temp]
  (let [r (fix-loop (messages task {:model orig}) temp 2 #(k-problem task %)
                    "Reply with the complete corrected form.")]
    {:content (:content r) :returned? (nil? (:problem r))
     :abstain (when (:problem r) :lint)
     :k-rounds (:rounds r) :k-log (:log r) :k-problem (some-> (:problem r) :text (#(subs % 0 (min 300 (count %)))))
     :completion-tokens (:tokens r) :wall-ms (:wall-ms r)}))

(defn final-code
  "The code a record would put in place of the target form, or nil."
  [r r-by-key]
  (let [group-of (fn [rec] (some-> (:refactor-content rec) strip-fences group-forms))]
    (case (:variant r)
      ("R" "R2") (if (:fallback r)
                   (some-> (:content r) strip-fences)
                   (let [g (group-of r) reply (some-> (:content r) strip-fences group-forms)]
                     (when (and (seq g) (seq reply)) (group-str (merge-group g reply)))))
      "R1" (let [src (r-by-key ["R" (:task r) (:sample r)])
                 g (group-of src) reply (some-> (:content r) strip-fences group-forms)]
             (when (and (seq g) (seq reply)) (group-str (merge-group g reply))))
      (some-> (:content r) strip-fences))))

(def ref-behavior (memoize (fn [task] (behavior task (reference-form task)))))

(defn strict-judge [task code]
  (let [{:keys [src]} (splice-text task code)
        path (str dev-dir "/" (:repo task) "/" (:file task))
        lint (remove #((baseline-kondo task) ((juxt :type :message) %)) (kondo-errors src path))
        hidden (run-check task code)
        ;; the bar is the reference solution: many instructions deliberately change tested behavior
        base (:tests (ref-behavior task))
        after (behavior task code)
        bad (fn [t] (+ (:fail t 0) (:error t 0)))
        suite-ok? (and (:evals? after) (<= (bad (:tests after)) (bad base)))]
    {:hidden-pass? (boolean (:check-pass? hidden)) :suite-ok? (boolean suite-ok?) :lint-ok? (empty? lint)
     :lint (mapv :message lint) :suite-after (:tests after)
     :strict-pass? (boolean (and (:check-pass? hidden) suite-ok? (empty? lint)))}))

(defn strict! [{:keys [in out]}]
  ;; own scratch copy, so this can run next to a model run
  (alter-var-root #'work-dir (constantly (str (fs/temp-dir) "/cljdelim-work-strict")))
  (let [rs (->> (str/split-lines (slurp (str root "/" in))) (remove str/blank?) (map edn/read-string))
        by-key (into {} (map (juxt (juxt :variant :task :sample) identity) rs))
        tasks (into {} (map (juxt :id identity) (load-tasks)))
        outf (str root "/" out)]
    (spit outf "")
    (doseq [r rs :let [t (tasks (:task r)) code (final-code r by-key)]]
      (let [j (if (and t code) (try (strict-judge t code) (catch Exception ex {:error (ex-message ex)})) {:no-code true})
            rec (merge (select-keys r [:variant :task :sample :check-pass? :returned?]) j)]
        (spit outf (str (pr-str rec) "\n") :append true)
        (println (:variant r) (name (:task r)) (:sample r) "hidden" (:check-pass? r) "->" (select-keys j [:hidden-pass? :suite-ok? :lint-ok? :strict-pass?]))
        (flush)))))

;; ---------------------------------------------------------------------------
;; commands

(defn parse-args [args]
  (loop [[a b & more :as args] args m {}]
    (cond (empty? args) m
          (str/starts-with? a "--") (recur more (assoc m (keyword (subs a 2)) b))
          :else (recur (rest args) (update m :pos (fnil conj []) a)))))

(defn verify [{:keys [tasks]}]
  (let [ts (select-tasks (load-tasks) (some-> tasks (str/split #",")))
        bad (atom 0)]
    (doseq [t ts]
      (let [src (slurp (str dev-dir "/" (:repo t) "/" (:file t)))
            zl (find-target src (:var t))
            form (some-> zl z/string)
            ol (try (one-line form) :ok (catch Exception ex (str "FAIL " (ex-message ex))))
            o (run-check t nil)
            ref (let [f (str root "/tasks/ref/" (name (:id t)) ".clj")]
                  (cond
                    (fs/exists? f) (slurp f)
                    (:ref-edits t) (reduce (fn [s [old new]]
                                             (let [i (str/index-of s old)]
                                               (when (or (nil? i) (not= i (str/last-index-of s old)))
                                                 (throw (ex-info (str (name (:id t)) ": ref-edit must match once: " old) {})))
                                               (str (subs s 0 i) new (subs s (+ i (count old))))))
                                           form (:ref-edits t))))
            r (if ref (run-check t ref) {:check-pass? false :error "no reference file"})
            ok? (and zl (= :ok ol) (not (:check-pass? o)) (:check-pass? r))]
        (when-not ok? (swap! bad inc))
        (println (format "%-10s %-4s target=%s lines=%-3d one-line=%s original-pass=%s reference-pass=%s"
                         (name (:id t)) (if ok? "ok" "BAD") (boolean zl) (count (str/split-lines (or form "")))
                         ol (:check-pass? o) (:check-pass? r)))
        (when-not ok?
          (println "   original:" (pr-str (dissoc o :check-pass?)))
          (println "   reference:" (pr-str (dissoc r :check-pass?))))))
    (println (count ts) "tasks," @bad "bad")
    (when (pos? @bad) (System/exit 1))))

(defn done-keys []
  (if (fs/exists? runs-file)
    (->> (str/split-lines (slurp runs-file)) (remove str/blank?)
         (map edn/read-string) (map (juxt :variant :task :sample :think)) set)
    #{}))

(defn run! [{:keys [variants tasks samples think]}]
  (let [vs (if variants (str/split variants #",") (keys run/variants))
        ts (select-tasks (load-tasks) (some-> tasks (str/split #",")))
        n (parse-long (or samples "3"))
        think? (= "on" think)
        done (done-keys)]
    (fs/create-dirs (fs/parent runs-file))
    (doseq [v vs t ts s (range (inc n))
            :let [k [v (:id t) s think?]] :when (not (done k))]
      (let [cfg (get run/variants v)
            temp (if (zero? s) 0.0 0.6)
            r? (:refactor cfg)
            res (try (cond r? (run-refactor-first t cfg temp)
                           (:tdd cfg) (run-tdd t temp)
                           (:t2 cfg) (run-t2 t temp)
                           (:t3 cfg) (run-t3 t temp (:repair cfg))
                           (:t4 cfg) (run-t4 t temp (:repair cfg))
                           (:t5 cfg) (run-t5* t temp (:repair cfg) cfg)
                           (:k cfg) (run-k t temp)
                           :else (call-model (request-body t cfg temp think?)))
                     (catch Exception ex {:error (str "request: " (ex-message ex))}))
            an (when (and (not r?) (not (:tdd cfg)) (not (:t2 cfg)) (not (:t3 cfg)) (not (:t4 cfg)) (not (:t5 cfg)) (:content res)) (analyze (:content res) (:var t)))
            chk (when (:parses? an) (run-check t (:form-str an)))
            rec (merge {:variant v :task (:id t) :kind (:kind t) :sample s :temperature temp :think think?
                        :model (:model cfg) :at (str (java.time.Instant/now))
                        :server (:url @server)}
                       res (dissoc an :form-str)
                       (select-keys chk [:evals? :check-pass? :asserts :tests])
                       (when-let [err (:error chk)] {:check-error err}))]
        (spit runs-file (str (pr-str rec) "\n") :append true)
        (println (format "%-3s %-10s s%d %-5s parse=%-5s bal=%-5s eval=%-5s pass=%-5s tok=%-5s %.1fs mtp=%s%s"
                         v (name (:id t)) s (if think? "think" "") (:parses? (or an rec)) (:delims-balanced? (or an rec))
                         (:evals? rec) (:check-pass? rec) (:completion-tokens res)
                         (/ (or (:wall-ms res) 0) 1000.0)
                         (some-> (:mtp res) ((fn [m] (format "%.1ftok/cyc" (or (:tok-per-cycle m) 0.0)))))
                         (cond r? (format " refactor-ok=%s helpers=%s main-lines=%s/%s" (:refactor-ok? res) (:n-helpers res)
                                          (:main-lines res) (:orig-lines res))
                               (:tdd cfg) (format " test-ok=%s test-rounds=%s tests-pass-ref=%s returned=%s edit-rounds=%s %s"
                                                  (:test-ok? res) (:test-rounds res) (:tests-pass-reference? res)
                                                  (:returned? res) (:edit-rounds res) (or (:abstain res) ""))
                               (:t2 cfg) (format " spec-ok=%s new-ref=%s upd=%s/%s coder=%s dispute=%s judge=%s returned=%s %s"
                                                 (:spec-ok? res) (:new-tests-pass-ref? res) (:n-updated-tests res)
                                                 (:updated-tests-pass-ref? res) (mapv :coder-rounds (:rounds res)) (mapv :disputed (remove :final (:rounds res)))
                                                 (mapv #(cond (:test-changed? %) "changed" (:judge-keep? %) "keep" :else "-") (remove :final (:rounds res)))
                                                 (:returned? res) (or (:abstain res) ""))
                               (:t4 cfg) (format " contract=%s rounds=%s reviews=%s/%s examples=%s ref=%s disputes=%s changed=%s returned=%s %s"
                                                 (:contract-approved? res) (:contract-rounds res) (:n-approvals res) (:n-reviews res)
                                                 (:n-examples res) (:contract-pass-ref? res) (:n-disputes res) (:n-test-changes res)
                                                 (:returned? res) (or (:abstain res) ""))
                               (:k cfg) (format " k-rounds=%s returned=%s" (:k-rounds res) (:returned? res))
                               (:t5 cfg) (format " reviews=%s/%s examples=%s returned=%s %s"
                                                 (:n-approvals res) (:n-reviews res) (mapv :n-examples (:steps res))
                                                 (:returned? res) (or (:abstain res) ""))
                               (:t3 cfg) (format " rounds=%s reviews=%s/%s tests-ref=%s returned=%s %s"
                                                 (:coder-rounds res) (:n-approvals res) (:n-reviews res) (:new-tests-pass-ref? res)
                                                 (:returned? res) (or (:abstain res) ""))
                               :else "")))
        (flush)))))

(let [[cmd & args] *command-line-args*
      opts (parse-args args)]
  (when-let [port (:port opts)] (reset! server (or (get servers port) (throw (ex-info (str "unknown port " port) {})))))
  (when-let [out (:out opts)] (alter-var-root #'runs-file (constantly (str root "/" out))))
  (case cmd
    "verify" (verify opts)
    "run" (run! opts)
    "run-r1" (run-r1! opts)
    "run-r2" (run-r2! opts)
    "strict" (strict! opts)
    "show-prompt" (let [[id v] (:pos opts)
                        t (first (select-tasks (load-tasks) [id]))]
                    (doseq [m (messages t (get variants (or v "A")))]
                      (println "---" (:role m)) (println (:content m))))
    (println "usage: bb scripts/run.clj verify|run|show-prompt ...")))
