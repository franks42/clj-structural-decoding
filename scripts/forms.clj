;; scripts/forms.clj — list top-level def-like forms with line count and max nesting depth.
;; usage: bb scripts/forms.clj <file>...
(require '[rewrite-clj.zip :as z] '[rewrite-clj.node :as n])

(defn depth [node]
  (if (n/inner? node)
    (inc (reduce max 0 (map depth (n/children node))))
    0))

(doseq [f *command-line-args*]
  (loop [zloc (z/of-string (slurp f) {:track-position? true})]
    (when zloc
      (let [node (z/node zloc)]
        (when (= :list (n/tag node))
          (let [[op nm] (->> (n/children node) (remove n/whitespace-or-comment?) (take 2))
                [r1] (z/position zloc)
                lines (count (re-seq #"\n" (n/string node)))]
            (println (format "%-45s %-12s %-35s L%-4d lines=%-3d depth=%d"
                             (str (.getName (java.io.File. f))) (n/string op) (some-> nm n/string) r1 (inc lines) (depth node))))))
      (recur (z/right zloc)))))
