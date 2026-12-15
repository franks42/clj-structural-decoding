#!/usr/bin/env bb
;; Swival --llm-filter, version 2 of the history reset (v1: reset-filter.clj).
;;
;;   swival ... --llm-filter "bb /path/reset-filter2.clj BASE_DIR FILE VAR"
;;
;; Differences from v1:
;; - Resets once per edit cycle: the cut is the first clean clj-kondo step after an edit, and it
;;   only moves when the agent edits again and lints clean again (v1 moved it on every clean lint).
;; - The summary for a cut is written once, when the cut first appears, and reused verbatim on later
;;   calls (stored in BASE_DIR/.git/reset2/), so the shortened history stays byte-identical and the
;;   server's prefix cache keeps working. v1 rebuilt it from the current file every call.
;; - Firmer hint (this is the version that matters, older ones don't exist) and more context:
;;   signatures of the same-file functions the target calls, the tests that mention it, and the
;;   diff of anything changed outside the target.
;; Each call is logged as one EDN line in BASE_DIR/.git/reset-filter.log.
(require '[cheshire.core :as json] '[clojure.string :as str] '[babashka.process :as p]
         '[babashka.fs :as fs] '[rewrite-clj.zip :as z] '[rewrite-clj.node :as n])

(defn args-of [tc] (try (json/parse-string (get-in tc [:function :arguments]) true) (catch Exception _ nil)))
(defn cmd-str [tc] (let [c (:command (args-of tc))] (str (if (string? c) c (str/join " " c)))))
(defn edit-call? [tc] (#{"edit_file" "write_file"} (get-in tc [:function :name])))
(defn kondo-call? [tc] (str/includes? (cmd-str tc) "clj-kondo"))
(defn test-call? [tc] (boolean (re-find #"\btest" (cmd-str tc))))
(defn clean-lint? [content] (boolean (re-find #"errors: 0\b" (str content))))

(defn steps
  "Assistant messages with their tool results: {:a idx :b end-idx :calls [...] :results {id content}}."
  [v]
  (for [i (range (count v)) :let [m (v i)] :when (= "assistant" (:role m))]
    (let [b (loop [j (inc i)] (if (and (< j (count v)) (= "tool" (:role (v j)))) (recur (inc j)) j))]
      {:a i :b b :calls (vec (:tool_calls m))
       :results (into {} (map (juxt :tool_call_id :content) (subvec v (inc i) b)))})))

(defn cut-step
  "The latest clean-lint step that is the first clean lint after an edit."
  [v]
  (loop [[s & more] (steps v) edited? false cut nil]
    (if-not s
      cut
      (let [edited? (or edited? (some edit-call? (:calls s)))
            clean? (some #(and (kondo-call? %) (clean-lint? (get (:results s) (:id %)))) (:calls s))]
        (if (and clean? edited?)
          (recur more false s)
          (recur more edited? cut))))))

(defn latest-test [v b]
  (let [ss (filter #(< (:a %) b) (steps v))
        test-steps (filter #(some test-call? (:calls %)) ss)
        t (last test-steps)
        edit-after? (and t (some #(and (> (:a %) (:a t)) (some edit-call? (:calls %))) ss))]
    (when t
      {:content (str/join "\n" (for [c (:calls t) :when (test-call? c)] (str (get (:results t) (:id c)))))
       :stale? (boolean edit-after?)})))

;; --- code context -----------------------------------------------------------------------------

(defn top-forms [src]
  (let [zl (z/of-string src {:track-position? true})]
    (loop [loc zl acc []]
      (if (nil? loc) acc (recur (z/right loc) (conj acc loc))))))

(defn def-name [loc]
  (when (z/list? loc)
    (let [kids (remove n/whitespace-or-comment? (n/children (z/node loc)))
          [d nm] kids]
      (when (and d nm (n/symbol-node? d) (str/starts-with? (str (n/sexpr d)) "def") (n/symbol-node? nm))
        (str (n/sexpr nm))))))

(defn signature
  "(defn name [args]) plus the first docstring line, for one top-level def."
  [loc]
  (let [kids (vec (remove n/whitespace-or-comment? (n/children (z/node loc))))
        head (str "(" (n/string (kids 0)) " " (n/string (kids 1)))
        doc (some #(when (= :token (n/tag %)) (let [v (try (n/sexpr %) (catch Exception _ nil))] (when (string? v) v))) (subvec kids 2))
        vecs (filter #(= :vector (n/tag %)) (subvec kids 2))
        arities (for [k (subvec kids 2) :when (= :list (n/tag k))
                      :let [f (first (remove n/whitespace-or-comment? (n/children k)))]
                      :when (and f (= :vector (n/tag f)))]
                  (n/string f))
        args (cond (seq vecs) [(n/string (first vecs))] (seq arities) arities :else [])]
    (str head (when (seq args) (str " " (str/join " " args))) ")"
         (when doc (str "  ; " (first (str/split-lines doc)))))))

(defn called-signatures [src var-name form-str]
  (let [syms (set (re-seq #"[\w\-\?\!\*\<\>\=\+\.]+" form-str))]
    (for [loc (top-forms src)
          :let [nm (def-name loc)]
          :when (and nm (not= nm var-name) (syms nm))]
      (signature loc))))

(defn covering-tests [dir var-name]
  (let [pat (re-pattern (str "(?<![\\w\\-])" (java.util.regex.Pattern/quote var-name) "(?![\\w\\-\\?\\!])"))]
    (for [f (fs/glob (str dir "/test") "**.clj*")
          :let [src (slurp (str f))]
          :when (re-find pat src)
          loc (try (top-forms src) (catch Exception _ nil))
          :let [s (z/string loc)]
          :when (and (str/starts-with? s "(deftest") (re-find pat s))]
      (str (fs/relativize dir f) ": " (def-name loc)))))

(defn current-form [src var-name]
  (some #(when (= var-name (def-name %)) %) (top-forms src)))

(defn diff-outside-target
  "git diff text for changes outside the target form (other files, or other parts of FILE)."
  [dir file loc]
  (let [{r1 :row r2 :end-row} (meta (z/node loc))
        d (:out (p/shell {:dir dir :out :string :err :string :continue true} "git" "diff" "-U0" "HEAD" "--" file))
        hunks (for [[_ s c] (re-seq #"(?m)^@@ -\S+ \+(\d+)(?:,(\d+))? @@" d)
                    :let [s (parse-long s) c (if c (parse-long c) 1)]]
                [s (+ s (max c 1) -1)])
        outside? (some (fn [[a b]] (or (< a r1) (> b r2))) hunks)
        others (:out (p/shell {:dir dir :out :string :err :string :continue true}
                              "git" "diff" "HEAD" "--" "." (str ":(exclude)" file)))
        untracked (:out (p/shell {:dir dir :out :string :err :string :continue true}
                                 "git" "ls-files" "--others" "--exclude-standard"))
        txt (str (when outside? (:out (p/shell {:dir dir :out :string :err :string :continue true} "git" "diff" "HEAD" "--" file)))
                 others
                 (when (seq (str/trim untracked)) (str "New files: " (str/join ", " (str/split-lines (str/trim untracked))) "\n")))]
    (when (seq (str/trim txt)) (subs txt 0 (min 4000 (count txt))))))

(defn summary [dir file var-name other-results test]
  (let [src (slurp (str dir "/" file))
        loc (current-form src var-name)
        form (some-> loc z/string)
        sigs (when form (called-signatures src var-name form))
        tests (try (vec (take 30 (covering-tests dir var-name))) (catch Exception _ []))
        outside (when loc (diff-outside-target dir file loc))]
    (str "State of the work. Your earlier steps (reads, edits, lint runs) were removed to save context; "
         "this message replaces them.\n\n"
         "You already made the change. This is the current, clj-kondo-clean version of `" var-name "` in `" file "`. "
         "It is the only version that matters: earlier versions no longer exist, so don't reconstruct, "
         "re-read or compare with them.\n\n```clojure\n"
         (or form "(could not extract the function; read it from the file)") "\n```\n\n"
         (if outside
           (str "Changes outside `" var-name "`:\n```diff\n" outside "\n```\n\n")
           (str "The rest of `" file "` and all other files are unchanged from the original.\n\n"))
         (when (seq sigs)
           (str "Functions in `" file "` that `" var-name "` calls (unchanged):\n"
                (str/join "\n" (map #(str "- `" % "`") sigs)) "\n\n"))
         (when (seq tests)
           (str "Tests that mention `" var-name "`:\n" (str/join "\n" (map #(str "- " %) tests)) "\n\n"))
         "clj-kondo reports no errors."
         (when (seq other-results)
           (str "\n\nOther results from that step:\n"
                (str/join "\n---\n" (map #(let [c (str %)] (subs c 0 (min 3000 (count c)))) other-results))))
         (if (and test (not (:stale? test)))
           (let [c (:content test)]
             (str "\n\nThe tests already ran on this version. Latest result (tail):\n"
                  (subs c (max 0 (- (count c) 600)))
                  "\n\nIf they passed, you are done: finish now with a short summary. Otherwise fix what they show."))
           "\n\nNext: run the tests with `bb test:bb`, fix anything they show, then finish with a short summary."))))

(let [[dir file var-name] *command-line-args*
      in (json/parse-string (slurp *in*) true)
      msgs (vec (:messages in))
      head (vec (take-while #(not= "assistant" (:role %)) msgs))
      cut (when (= "agent" (:call_kind in)) (cut-step msgs))
      out (if (or (nil? cut) (<= (:a cut) (count head)))
            msgs
            (let [kid (str/replace (str/join "_" (map :id (:calls cut))) #"[^\w\-]" "")
                  f (str dir "/.git/reset2/" kid ".txt")
                  text (if (fs/exists? f)
                         (slurp f)
                         (let [other (for [c (:calls cut) :when (not (kondo-call? c))] (get (:results cut) (:id c)))
                               t (summary dir file var-name other (latest-test msgs (:b cut)))]
                           (fs/create-dirs (fs/parent f))
                           (spit f t)
                           t))]
              (into (conj head {:role "user" :content text}) (subvec msgs (:b cut)))))
      size #(count (json/generate-string %))]
  (try
    (spit (str dir "/.git/reset-filter.log")
          (str (pr-str {:kind (:call_kind in) :reset? (not= out msgs) :cut (:a cut) :msgs-in (count msgs)
                        :msgs-out (count out) :chars-in (size msgs) :chars-out (size out)}) "\n")
          :append true)
    (catch Exception _ nil))
  (println (json/generate-string {:messages out})))
