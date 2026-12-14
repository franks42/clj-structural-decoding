# scripts/corpus_delims.py — tokenize real Clojure sources with canonical vs split Qwen4 tokenization.
# usage: python corpus_delims.py <model-dir> <src-dir>...
import ast, collections, pathlib, sys
import tiktoken
from tiktoken.load import load_tiktoken_bpe

model_dir = pathlib.Path(sys.argv[1])
pat = next(ast.literal_eval(n.value) for n in ast.walk(ast.parse((model_dir / "tokenization_qwen4.py").read_text()))
           if isinstance(n, ast.Assign) and any(getattr(t, "id", None) == "pat_str" for t in n.targets))
ranks = load_tiktoken_bpe(str(model_dir / "tiktoken.model"))
enc = tiktoken.Encoding(name="c", pat_str=pat, mergeable_ranks=ranks, special_tokens={})
split_pat = r" ?[()\[\]{}]|" + pat.replace(r" ?[^\s\p{L}\p{M}\p{N}]+[\r\n]*", r" ?[^\s\p{L}\p{M}\p{N}()\[\]{}]+[\r\n]*")  # see inspect_delims_tiktoken.py
enc_s = tiktoken.Encoding(name="s", pat_str=split_pat, mergeable_ranks=ranks, special_tokens={})
D = set("()[]{}")
s_of = lambda i: enc.decode_single_token_bytes(i).decode("utf-8", "replace")
ok = lambda s: s in D or (len(s) == 2 and s[0] == " " and s[1] in D)

files = [p for d in sys.argv[2:] for p in pathlib.Path(d).rglob("*") if p.suffix in (".clj", ".cljc", ".cljs", ".edn")
         and not any(x in p.parts for x in ("target", ".cpcache", "node_modules", ".clj-kondo", ".lsp", ".git"))]
tot = tot_s = delim_tok = merged_tok = pure_tok = leak = 0
cnt = collections.Counter()
for p in files:
    t = p.read_text(errors="replace")
    ids = enc.encode_ordinary(t)
    ids_s = enc_s.encode_ordinary(t)
    tot += len(ids); tot_s += len(ids_s)
    leak += sum(1 for i in ids_s if any(c in D for c in s_of(i)) and not ok(s_of(i)))
    for i in ids:
        s = s_of(i)
        if any(c in D for c in s):
            delim_tok += 1
            if not ok(s):
                merged_tok += 1; cnt[s] += 1
                if s.strip() and set(s.strip()) <= D: pure_tok += 1
print(f"files: {len(files)} | tokens canonical: {tot} | split: {tot_s} (+{100*(tot_s-tot)/tot:.1f}%)")
print(f"delimiter-bearing tokens: {delim_tok} | merged: {merged_tok} ({100*merged_tok/delim_tok:.1f}%) | "
      f"of which delimiter-only runs: {pure_tok}")
print(f"merged tokens left after split: {leak}")
print("top 30 merged tokens:", [(repr(s), n) for s, n in cnt.most_common(30)])
