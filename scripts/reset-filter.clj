#!/usr/bin/env bb
;; Swival --llm-filter: once clj-kondo has come back clean, drop the history that led there
;; (old file reads, edits, lint output) and restart the conversation from the file as it is now.
;;
;;   swival ... --llm-filter "bb /path/reset-filter.clj BASE_DIR FILE VAR"
;;
;; Swival sends {"messages": [...], "call_kind": ...} on stdin before every model request and uses
;; the messages printed on stdout. The filter keeps no state between calls: every call rewrites the
;; same way (cut after the last clean clj-kondo step), so the shortened history starts identically
;; on later calls and the server's prefix cache keeps working after one re-processing.
;; Each call is logged as one EDN line in BASE_DIR/.git/reset-filter.log.
(require '[cheshire.core :as json] '[clojure.string :as str] '[babashka.process :as p]
         '[rewrite-clj.zip :as z])

(defn clean-lint? [content]
  (boolean (re-find #"errors: 0\b" (str content))))

(defn kondo-call-ids
  "ids of run_command / run_shell_command tool calls that ran clj-kondo, in an assistant message."
  [msg]
  (set (for [tc (:tool_calls msg)
             :let [args (try (json/parse-string (get-in tc [:function :arguments]) true) (catch Exception _ nil))
                   cmd (:command args)
                   cmd-str (if (string? cmd) cmd (str/join " " cmd))]
             :when (str/includes? (str cmd-str) "clj-kondo")]
         (:id tc))))

(defn call-kinds
  "{tool_call_id kind} for the dropped region: :edit for file edits, :test for test runs."
  [msgs]
  (into {} (for [m msgs :when (= "assistant" (:role m)) tc (:tool_calls m)
                 :let [nm (get-in tc [:function :name])
                       args (try (json/parse-string (get-in tc [:function :arguments]) true) (catch Exception _ nil))
                       cmd (let [c (:command args)] (if (string? c) c (str/join " " c)))]
                 :let [k (cond (#{"edit_file" "write_file"} nm) :edit
                               (re-find #"\btest" (str cmd)) :test)]
                 :when k]
             [(:id tc) k])))

(defn latest-test
  "The latest test result in msgs, and whether any edit came after it."
  [msgs]
  (let [kinds (call-kinds msgs)
        v (vec msgs)
        idx (fn [k] (last (keep-indexed (fn [i m] (when (and (= "tool" (:role m)) (= k (kinds (:tool_call_id m)))) i)) v)))
        ti (idx :test) ei (idx :edit)]
    (when ti {:content (str (:content (v ti))) :stale? (boolean (and ei (> ei ti)))})))

(defn last-clean-step
  "Index range [a b) of the last assistant message that ran clj-kondo with a clean result, plus its
  tool results: a = the assistant message, b = first index after its tool results."
  [msgs]
  (let [v (vec msgs)]
    (last
     (for [i (range (count v))
           :let [m (v i)]
           :when (= "assistant" (:role m))
           :let [ids (kondo-call-ids m)]
           :when (seq ids)
           :let [b (loop [j (inc i)] (if (and (< j (count v)) (= "tool" (:role (v j)))) (recur (inc j)) j))
                 results (subvec v (inc i) b)]
           :when (some #(and (ids (:tool_call_id %)) (clean-lint? (:content %))) results)]
       [i b results ids]))))

(defn current-form [dir file var-name]
  (try
    (let [src (slurp (str dir "/" file))
          zl (z/of-string src {:track-position? true})]
      (loop [loc zl]
        (cond (nil? loc) nil
              (and (z/list? loc)
                   (let [[d n] (take 2 (z/child-sexprs loc))]
                     (and (symbol? d) (str/starts-with? (name d) "def") (= (str n) var-name))))
              (z/string loc)
              :else (recur (z/right loc)))))
    (catch Exception _ nil)))

(defn summary [dir file var-name other-results test]
  (let [form (current-form dir file var-name)
        stat (str/trim (:out (p/shell {:dir dir :out :string :err :string :continue true}
                                      "git" "diff" "--stat" "HEAD")))]
    (str "Progress so far (earlier steps were removed to save context): you already made the change. "
         "`" file "` now contains this version of `" var-name "`:\n\n```clojure\n"
         (or form "(could not extract the function; read the file)") "\n```\n\n"
         (when (seq stat) (str "Changed files: \n" stat "\n\n"))
         "clj-kondo reports no errors."
         (when (seq other-results)
           (str "\n\nOther results from that step:\n"
                (str/join "\n---\n" (map #(let [c (str (:content %))] (subs c 0 (min 3000 (count c)))) other-results))))
         (cond
           (and test (not (:stale? test)))
           (let [c (:content test)]
             (str "\n\nThe tests already ran on this version. Latest result (tail):\n"
                  (subs c (max 0 (- (count c) 600)))
                  "\n\nIf they passed, you are done: finish now with a short summary. "
                  "Otherwise fix what they show."))
           :else
           "\n\nNext: run the tests with `bb test:bb`, fix anything they show, then finish with a short summary."))))

(let [[dir file var-name] *command-line-args*
      in (json/parse-string (slurp *in*) true)
      msgs (:messages in)
      step (when (= "agent" (:call_kind in)) (last-clean-step msgs))
      head (vec (take-while #(not= "assistant" (:role %)) msgs))
      out (if-not step
            msgs
            (let [[a b results ids] step]
              (if (<= a (count head))
                msgs
                (into (conj head {:role "user" :content (summary dir file var-name (remove #(ids (:tool_call_id %)) results)
                                                                 (latest-test (subvec (vec msgs) 0 b)))})
                      (subvec (vec msgs) b)))))
      size #(count (json/generate-string %))]
  (try
    (spit (str dir "/.git/reset-filter.log")
          (str (pr-str {:kind (:call_kind in) :reset? (not= out msgs) :msgs-in (count msgs) :msgs-out (count out)
                        :chars-in (size msgs) :chars-out (size out)}) "\n")
          :append true)
    (catch Exception _ nil))
  (println (json/generate-string {:messages out})))
