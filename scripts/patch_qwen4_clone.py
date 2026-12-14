# scripts/patch_qwen4_clone.py — Phase 2 patch for a CLONE of the Qwen4 model folder.
# Qwen4 has no tokenizer.json, so this replaces patch_tokenizer.py:
#   1. tokenization_qwen4.py: prepend the delimiter split ` ?[()\[\]{}]|` to the hardcoded pat_str
#   2. tokenizer_config.json: same change to pretokenize_regex (unused by the class; kept consistent)
#   3. generation_config.json: suppress_tokens = merged-delimiter IDs (merged with any existing)
# Then loads the clone with transformers (trust_remote_code) and checks tokenization + round-trip.
#
# usage: python patch_qwen4_clone.py <clone-dir> <merged_delim_ids.json> [--no-suppress]
#   --no-suppress: tokenizer patch only, generation_config untouched (variant C0)
# Run with a Python that has transformers + tiktoken (e.g. the oMLX dev .venv).
import json, pathlib, sys

clone, ids_path = pathlib.Path(sys.argv[1]).expanduser().resolve(), pathlib.Path(sys.argv[2])
SUPPRESS = "--no-suppress" not in sys.argv[3:]
if str(clone).startswith(str(pathlib.Path("~/.omlx/models").expanduser().resolve())):
    sys.exit(f"refusing to patch inside the original model dir: {clone}")

SPLIT = r" ?[()\[\]{}]"
# Prepending SPLIT alone is not enough: tiktoken applies one alternation, so a match starting on a
# non-delimiter char (e.g. `"]`, ` #(`, `.)`) still swallows delimiters via the punctuation clause.
PUNCT_OLD = r" ?[^\s\p{L}\p{M}\p{N}]+[\r\n]*"
PUNCT_NEW = r" ?[^\s\p{L}\p{M}\p{N}()\[\]{}]+[\r\n]*"
MARK = '        r"' + SPLIT + '|"  # cljdelim: one token per structural delimiter\n'

# 1. tokenizer class
py = clone / "tokenization_qwen4.py"
src = py.read_bytes().decode()  # keep CRLF line endings as shipped
NL = "\r\n" if "\r\n" in src else "\n"
if "cljdelim" not in src:
    anchor = "    pat_str = (" + NL
    punct_line = '        r"|' + PUNCT_OLD + '"' + NL
    assert src.count(anchor) == 1, "pat_str anchor not found exactly once"
    assert src.count(punct_line) == 1, "punctuation clause not found exactly once"
    src = src.replace(anchor, anchor + MARK.replace("\n", NL))
    src = src.replace(punct_line, '        r"|' + PUNCT_NEW + '"  # cljdelim: no delimiters here' + NL)
    py.write_bytes(src.encode())

# 2. tokenizer_config.json
tc_path = clone / "tokenizer_config.json"
tc = json.loads(tc_path.read_text())
if not tc.get("pretokenize_regex", "").startswith(SPLIT + "|"):
    assert PUNCT_OLD in tc["pretokenize_regex"]
    tc["pretokenize_regex"] = SPLIT + "|" + tc["pretokenize_regex"].replace(PUNCT_OLD, PUNCT_NEW)
    tc_path.write_text(json.dumps(tc, indent=2, ensure_ascii=False) + "\n")

# 3. generation_config.json
ids = json.loads(ids_path.read_text())
assert all(isinstance(i, int) and 0 <= i < 248044 for i in ids), "non-base (special) token id in list"
gc_path = clone / "generation_config.json"
gc = json.loads(gc_path.read_text())
specials = set(gc.get("eos_token_id", [])) | {gc.get("bos_token_id"), gc.get("pad_token_id")}
assert not specials & set(ids), "suppress list contains eos/bos/pad"
if SUPPRESS:
    gc["suppress_tokens"] = sorted(set(gc.get("suppress_tokens", [])) | set(ids))
    gc_path.write_text(json.dumps(gc, indent=4) + "\n")

# verify through the real remote-code path (xgrammar needs oMLX's torch stub to import)
from omlx._torch_stub import install; install()
from transformers import AutoTokenizer
tok = AutoTokenizer.from_pretrained(str(clone), trust_remote_code=True)
assert tok.pat_str.startswith(SPLIT + "|") and PUNCT_NEW in tok.pat_str, "patched pat_str not active"
D = set("()[]{}")
for s in ['(let [{:keys [a]} m] (str "x (y)" a))',
          '(defn handler [{:keys [db params] :as req}]\n  (let [user (q/find-user db (:email params))]\n'
          '    {:status 200 :body (select-keys user [:id :name])}))',
          'Prose stays canonical: (e.g. this), [1], {x}. Code: #(inc %) #{1 2} @(atom {})']:
    ids_ = tok.encode(s, allow_special_tokens=False)
    assert tok.decode(ids_) == s, f"round-trip failed: {s!r}"
    pieces = [tok.decode([i]) for i in ids_]
    bad = [p for p in pieces if any(c in D for c in p) and not (p in D or (len(p) == 2 and p[0] == " " and p[1] in D))]
    assert not bad, f"merged delimiter tokens remain: {bad}"
    assert not set(ids_) & set(ids), "encoder produced a suppressed id"
    print(pieces)
think = tok.encode("<think>\n</think>\n", allow_special_tokens=True)
print("think tokens:", think, "(must not be suppressed)")
assert not set(think) & set(gc.get("suppress_tokens", []))
print(f"patched OK: {clone.name} | suppress_tokens: {len(gc.get('suppress_tokens', []))}")
