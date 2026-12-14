# scripts/patch_tokenizer.py — usage: python patch_tokenizer.py in.json out.json
import json, sys
from tokenizers import Tokenizer
src, dst = sys.argv[1], sys.argv[2]
cfg = json.load(open(src))
old = cfg["pre_tokenizer"]
cfg["pre_tokenizer"] = {"type": "Sequence", "pretokenizers": [
    {"type": "Split", "pattern": {"Regex": r" ?[()\[\]{}]"}, "behavior": "Isolated", "invert": False},
    old]}
tok = Tokenizer.from_str(json.dumps(cfg))           # fails loudly if the JSON is invalid
s = '(let [{:keys [a]} m] (str "x (y)" a))'
assert tok.decode(tok.encode(s).ids) == s, "round-trip failed"
json.dump(cfg, open(dst, "w"), ensure_ascii=False)
print("patched OK")
