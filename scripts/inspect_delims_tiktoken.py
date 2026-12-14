# scripts/inspect_delims_tiktoken.py — Qwen4 variant of inspect_delims.py
# Qwen4 ships no tokenizer.json: vocab is tiktoken.model, split regex is the hardcoded
# `pat_str` in tokenization_qwen4.py. Both are read from the model folder (read-only).
#
# usage: python inspect_delims_tiktoken.py <model-dir> <out-dir>
import ast, json, sys, pathlib
import tiktoken
from tiktoken.load import load_tiktoken_bpe

model_dir, out_dir = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
out_dir.mkdir(parents=True, exist_ok=True)

def read_pat_str(py_path):
    """Pull the class attribute `pat_str` out of tokenization_qwen4.py without importing it."""
    for node in ast.walk(ast.parse(py_path.read_text())):
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "pat_str" for t in node.targets):
            return ast.literal_eval(node.value)
    raise SystemExit("pat_str not found")

pat_str = read_pat_str(model_dir / "tokenization_qwen4.py")
ranks = load_tiktoken_bpe(str(model_dir / "tiktoken.model"))  # base tokens only: specials excluded by construction
enc = tiktoken.Encoding(name="qwen4", pat_str=pat_str, mergeable_ranks=ranks, special_tokens={})
SPLIT = r" ?[()\[\]{}]"
# split = prepend the delimiter alternative AND drop delimiters from the punctuation clause;
# prepend alone leaks merges that start on a non-delimiter char ("] , #( , .) ...)
PUNCT_OLD, PUNCT_NEW = r" ?[^\s\p{L}\p{M}\p{N}]+[\r\n]*", r" ?[^\s\p{L}\p{M}\p{N}()\[\]{}]+[\r\n]*"
assert PUNCT_OLD in pat_str
enc_split = tiktoken.Encoding(name="qwen4-split", pat_str=SPLIT + "|" + pat_str.replace(PUNCT_OLD, PUNCT_NEW),
                              mergeable_ranks=ranks, special_tokens={})

D = set("()[]{}")
def s_of(i): return enc.decode_single_token_bytes(i).decode("utf-8", "replace")
def is_allowed(s): return s in D or (len(s) == 2 and s[0] == " " and s[1] in D)

merged = [i for i in range(len(ranks)) if any(c in D for c in s_of(i)) and not is_allowed(s_of(i))]
pure = [i for i in merged if s_of(i).strip() and set(s_of(i).strip()) <= D]   # delimiter runs, maybe with whitespace
bare = [i for i in pure if set(s_of(i)) <= D]                                 # delimiter runs, no whitespace
ranked = sorted(bare, key=lambda i: len(s_of(i))) + sorted(set(pure) - set(bare), key=lambda i: len(s_of(i)))

json.dump(sorted(merged), open(out_dir / "merged_delim_ids.json", "w"))
json.dump(sorted(pure), open(out_dir / "pure_delim_ids.json", "w"))
json.dump(ranked[:300], open(out_dir / "bias_delim_ids.json", "w"))

print(f"vocab (base): {len(ranks)} | merged-delimiter tokens: {len(merged)} | "
      f"delimiter-only runs: {len(pure)} | of which without whitespace: {len(bare)}")
print(f"logit_bias list: {min(300, len(ranked))} of {len(ranked)} delimiter-only runs")
print("allowed single-delimiter tokens present:",
      sorted(s_of(i) for i in range(len(ranks)) if is_allowed(s_of(i))))
print("longest bare runs:", [s_of(i) for i in sorted(bare, key=lambda i: -len(s_of(i)))[:15]])
print("sample merged (mixed) tokens:", [s_of(i) for i in merged if i not in set(pure)][:40])

extra = '(f ["a" "b"] #(inc %) #{1} @(atom {}) x.) (:k m)'
formatted = ('(defn handler [{:keys [db params] :as req}]\n'
             '  (let [user (q/find-user db (:email params))]\n'
             '    {:status 200 :body (select-keys user [:id :name])}))')
one_line = ('(defn handler [{:keys [db params] :as req}] '
            '(let [user (q/find-user db (:email params))] '
            '{:status 200 :body (select-keys user [:id :name])}))')
minimal = ('(defn handler[{:keys[db params]:as req}]'
           '(let[user(q/find-user db(:email params))]'
           '{:status 200 :body(select-keys user[:id :name])}))')

print("\ncanonical tokenization (formatted):")
print([s_of(i) for i in enc.encode_ordinary(formatted)])
print("split tokenization (formatted):")
print([s_of(i) for i in enc_split.encode_ordinary(formatted)])
print("\n| format    | canonical | split-delims |")
print("| --------- | --------- | ------------ |")
for name, s in [("formatted", formatted), ("one line", one_line), ("minimal", minimal)]:
    a, b = enc.encode_ordinary(s), enc_split.encode_ordinary(s)
    assert enc.decode(a) == s and enc_split.decode(b) == s, "round-trip failed"
    print(f"| {name:<9} | {len(a):>9} | {len(b):>12} |")

# with the split regex, can any merged token still be produced on the sample? (should be none)
left = [s_of(i) for t in (formatted, extra) for i in enc_split.encode_ordinary(t) if i in set(merged)]
print("split tokenization (extra):", [s_of(i) for i in enc_split.encode_ordinary(extra)])
print("\nmerged tokens surviving split on samples:", left)
assert not left
