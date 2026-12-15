#!/usr/bin/env bb
;; clj-kondo gate for coding agents: lint every changed Clojure file in a git work tree and
;; report clj-kondo errors that the agent introduced (errors not present at HEAD).
;;
;;   Swival reviewer:   swival ... --reviewer "bb /path/kondo-gate.clj swival"
;;                      (Swival appends base_dir, answer on stdin; exit 0 accept, 1 retry w/ stdout)
;;   Claude Stop hook:  {"type":"command","command":"bb /path/kondo-gate.clj claude"}
;;                      (hook JSON on stdin with cwd; prints {"decision":"block","reason":...} to block)
;;
;; Gives up (accepts) after KONDO_GATE_MAX blocking rounds (default 3). Each call is logged as one
;; EDN line in .git/kondo-gate.log, outside the work tree.
(require '[babashka.process :as p] '[babashka.fs :as fs] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str])

(def max-rounds (or (some-> (System/getenv "KONDO_GATE_MAX") parse-long) 3))

(defn sh [dir & args]
  (apply p/shell {:dir dir :out :string :err :string :continue true} (map str args)))

(defn errors [dir src path]
  (let [r (p/shell {:dir dir :in src :out :string :err :string :continue true}
                   "clj-kondo" "--lint" "-" "--filename" path "--config" "{:output {:format :edn}}")]
    (->> (try (:findings (edn/read-string (:out r))) (catch Exception _ nil))
         (filter #(= :error (:level %))))))

(defn changed-files [dir]
  (->> (concat (str/split-lines (:out (sh dir "git" "diff" "--name-only" "HEAD")))
               (str/split-lines (:out (sh dir "git" "ls-files" "--others" "--exclude-standard"))))
       (remove str/blank?) distinct
       (filter #(re-find #"\.clj[cs]?$" %))
       (filter #(fs/exists? (str dir "/" %)))))

(defn new-errors
  "Errors in the current file that HEAD doesn't have, matched on type+message (rows shift)."
  [dir path]
  (let [now (errors dir (slurp (str dir "/" path)) path)
        head-src (let [r (sh dir "git" "show" (str "HEAD:" path))] (when (zero? (:exit r)) (:out r)))
        before (frequencies (map (juxt :type :message) (when head-src (errors dir head-src path))))]
    (loop [[e & more] now left before acc []]
      (if-not e
        acc
        (let [k ((juxt :type :message) e)]
          (if (pos? (get left k 0))
            (recur more (update left k dec) acc)
            (recur more left (conj acc (assoc e :file path)))))))))

(defn gate [dir]
  (let [logf (str dir "/.git/kondo-gate.log")
        round (inc (if (fs/exists? logf) (count (remove str/blank? (str/split-lines (slurp logf)))) 0))
        errs (mapcat #(new-errors dir %) (changed-files dir))
        block? (and (seq errs) (<= round max-rounds))
        msg (when (seq errs)
              (str "clj-kondo reports errors your change introduced:\n"
                   (str/join "\n" (for [e errs] (format "%s:%s:%s: error: %s" (:file e) (:row e) (:col e) (:message e))))
                   "\nFix these errors in the file, then finish."))]
    (spit logf (str (pr-str {:round round :errors (count errs) :blocked block?
                             :messages (mapv (juxt :file :row :message) errs)}) "\n") :append true)
    {:block? block? :msg msg}))

(let [[mode base-dir] *command-line-args*]
  (case mode
    "swival" (let [_ (slurp *in*)
                   {:keys [block? msg]} (gate base-dir)]
               (if block? (do (println msg) (System/exit 1)) (System/exit 0)))
    "claude" (let [in (json/parse-string (slurp *in*) true)
                   {:keys [block? msg]} (gate (or (:cwd in) (System/getProperty "user.dir")))]
               (when block? (println (json/generate-string {:decision "block" :reason msg})))
               (System/exit 0))
    (do (binding [*out* *err*] (println "usage: kondo-gate.clj swival BASE_DIR | claude")) (System/exit 2))))
