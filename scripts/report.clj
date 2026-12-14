;; scripts/report.clj — aggregate results/runs.edn into Markdown tables.
;; usage: bb scripts/report.clj [runs.edn] [--think on|off]
(ns report
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(def args *command-line-args*)
(def file (or (first (remove #(str/starts-with? % "--") (remove #{"on" "off"} args))) "results/runs.edn"))
(def think? (= "on" (second (drop-while #(not= "--think" %) args))))

(def runs (->> (str/split-lines (slurp file)) (remove str/blank?) (map edn/read-string)
               (filter #(= think? (boolean (:think %))))))

(def order ["A" "A1" "B" "D" "C" "C1" "C0"])

(defn pct [k n] (if (pos? n) (format "%d/%d (%.0f%%)" k n (* 100.0 (/ k n))) "-"))
(defn mean [xs] (let [xs (remove nil? xs)] (when (seq xs) (/ (reduce + xs) (double (count xs))))))
(defn f1 [x] (if x (format "%.1f" (double x)) "-"))
(defn f0 [x] (if x (format "%.0f" (double x)) "-"))

(defn table [header rows]
  (let [cells (cons header rows)
        w (apply map (fn [& col] (apply max (map count col))) cells)
        line (fn [r] (str "| " (str/join " | " (map #(format (str "%-" %2 "s") %1) r w)) " |"))]
    (str/join "\n" (concat [(line header) (str "| " (str/join " | " (map #(apply str (repeat % "-")) w)) " |")]
                           (map line rows)))))

(defn quality-row [label rs]
  (let [n (count rs) c (fn [p] (count (filter p rs)))]
    [label (str n)
     (pct (c :check-pass?) n)
     (pct (c :evals?) n)
     (pct (c :parses?) n)
     (pct (c #(not (:delims-balanced? %))) n)
     (pct (c :single-form?) n)
     (pct (c #(= "length" (:finish-reason %))) n)]))

(def quality-header ["variant" "n" "check pass" "evals" "parses" "delim error" "single form" "hit token cap"])

(defn cost-row [label rs]
  (let [ok (remove #(= "length" (:finish-reason %)) rs)]
    [label
     (f0 (mean (map :completion-tokens rs)))
     (f0 (mean (map :completion-tokens ok)))
     (f1 (mean (map #(some-> (:total-time-s %)) rs)))
     (f0 (mean (map :gen-tps rs)))
     (f1 (mean (map #(get-in % [:mtp :tok-per-cycle]) rs)))
     (let [a (reduce + (keep #(get-in % [:mtp :accepted]) rs)) d (reduce + (keep #(get-in % [:mtp :drafted]) rs))]
       (if (pos? d) (format "%.0f%%" (* 100.0 (/ a d))) "-"))
     (let [a (reduce + (keep #(get-in % [:mtp :copy-accepted]) rs)) d (reduce + (keep #(get-in % [:mtp :copy-proposed]) rs))]
       (if (pos? d) (format "%.0f%%" (* 100.0 (/ a d))) "-"))
     (str (count (filter :mtp rs)) "/" (count rs))]))

(def cost-header ["variant" "out tok (all)" "out tok (no cap)" "gen s" "tok/s" "tok/cycle" "MTP accept" "copy accept" "MTP active"])

(defn by-variant [rs] (let [g (group-by :variant rs)] (for [v order :when (g v)] [v (g v)])))

(println (str "# Results (" (count runs) " runs, thinking " (if think? "on" "off") ", from " file ")\n"))
(println "## Quality, all samples\n")
(println (table quality-header (for [[v rs] (by-variant runs)] (quality-row v rs))))
(println "\n## Quality, greedy only (temperature 0)\n")
(println (table quality-header (for [[v rs] (by-variant (filter #(zero? (:sample %)) runs))] (quality-row v rs))))
(doseq [kind [:small :deep-nesting :long-form]]
  (println (str "\n## Quality, kind " (name kind) "\n"))
  (println (table quality-header (for [[v rs] (by-variant (filter #(contains? (:kind %) kind) runs))] (quality-row v rs)))))
(println "\n## Cost\n")
(println (table cost-header (for [[v rs] (by-variant runs)] (cost-row v rs))))
(println "\n## Check pass per task (all samples)\n")
(let [tasks (sort (distinct (map :task runs)))
      g (group-by (juxt :task :variant) runs)
      vs (filter (set (map :variant runs)) order)]
  (println (table (cons "task" vs)
                  (for [t tasks]
                    (cons (name t) (for [v vs :let [rs (g [t v])]]
                                     (if rs (str (count (filter :check-pass? rs)) "/" (count rs)) "-")))))))
