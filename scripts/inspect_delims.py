# scripts/inspect_delims.py — usage: python inspect_delims.py path/to/tokenizer.json
import json, sys
from tokenizers import Tokenizer

path = sys.argv[1]
tok = Tokenizer.from_file(path)
D = set("()[]{}")
vocab = tok.get_vocab()
special = {t.content for t in tok.get_added_tokens_decoder().values()} if hasattr(tok, "get_added_tokens_decoder") else set()

def is_allowed(s):
    """A delimiter token is allowed iff it is exactly one delimiter, optionally with ONE leading space."""
    return s in D or (len(s) == 2 and s[0] == " " and s[1] in D)

merged = []
for t, i in vocab.items():
    s = tok.decode([i])
    if t in special:
        continue
    if any(c in D for c in s) and not is_allowed(s):
        merged.append(i)
pure = [i for i in merged if set(tok.decode([i]).strip()) <= D]          # delimiter runs, maybe with whitespace
bare = [i for i in pure if set(tok.decode([i])) <= D]                    # delimiter runs, no whitespace at all
print("vocab:", len(vocab), "| merged-delimiter tokens:", len(merged),
      "| delimiter-only runs:", len(pure), "| of which without whitespace:", len(bare))
json.dump(sorted(merged), open("merged_delim_ids.json", "w"))   # -> suppress_tokens (variant C)
json.dump(sorted(pure), open("pure_delim_ids.json", "w"))
# variant B (logit_bias, cap 300): whitespace-free runs first, then the rest, shortest first
ranked = sorted(bare, key=lambda i: len(tok.decode([i]))) + \
         sorted(set(pure) - set(bare), key=lambda i: len(tok.decode([i])))
json.dump(ranked[:300], open("bias_delim_ids.json", "w"))
print("logit_bias list:", min(300, len(ranked)), "of", len(ranked), "delimiter-only runs")

sample = '(defn handler [{:keys [db params] :as req}]\n  (let [user (q/find-user db (:email params))]\n    {:status 200 :body (select-keys user [:id :name])}))'
print([tok.decode([i]) for i in tok.encode(sample).ids])
