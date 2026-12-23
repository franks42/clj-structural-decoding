# HANDOFF: Delimiter tokenization & constrained decoding for a Clojure form-editor (local oMLX)

For: Claude Code on Frank's MacBook Pro M5 Max (128 GB)
Written: 2026-12-13, from a claude.ai research session
Status: ~~experiment design + scripts; nothing has been run on the Mac yet~~ run; see [STATUS.md](STATUS.md) and results/report.md

## 1. Goal

Find out whether changing **how Clojure delimiters are tokenized and decoded** makes a small,
stateless "form editor" agent on the local model more reliable and/or cheaper.

The editor agent: fixed system prompt (cacheable prefix) + one target top-level form + an
instruction → it returns **exactly one replacement top-level form**. The harness splices it in
and validates by evaluation.

Hypotheses to test:

- H1: Forcing one token per structural delimiter (no merged `)))`, `(def`, ` [{` tokens) reduces
  delimiter errors and/or improves first-try eval pass rate.
- H2: Condensing code to one line (newlines/indent → single spaces) cuts tokens without hurting
  quality.
- H3: Grammar-constrained decoding (oMLX `structured_outputs.grammar`) eliminates unbalanced
  output at acceptable speed cost.
- Cost side: each variant's effect on output tokens, tok/s, and speculative decoding
  (MTP/DFlash2) acceptance.

Baseline expectation (be honest in the report): frontier models already rarely make paren errors,
so effects on the local model may be small. A null result is a valid result.

## 2. Hard constraints

- **Never modify the original model folder or Frank's main oMLX config.** Work on an APFS clone of
  the model folder (`cp -cR`, near-zero disk cost) registered as a separate model.
- oMLX keeps serving on `127.0.0.1` only. Any helper server you write binds `127.0.0.1` by default.
- Phase 4's `trust_remote_code` is only ever enabled on the cloned experimental model, never on
  others. Phase 4 is optional — do not start it unless Phase 3 shows H1 is worth pursuing.
- Write the harness in **Babashka**. Python is fine only for the tokenizer scripts (uses the HF
  `tokenizers` lib) — run them in a venv.
- Keep everything in this repo: scripts in `scripts/`, task corpus in `tasks/`, results in
  `results/`. Commit as you go.

## 3. Background findings (from the research session)

### 3.1 How bad the merging is (measured on **Qwen3's** tokenizer as a stand-in — re-check on Qwen4)

- With the script's definition below (allowed = one delimiter, optionally with one leading space),
  Qwen3 has 5,339 merged-delimiter tokens; 367 are delimiter-only runs (`))`, `}))`, `))]\n`,
  ` ((`, …), 87 of those with no whitespace at all. The `logit_bias` cap is 300, so variant B
  covers the 87 whitespace-free runs plus the 213 shortest others; mixed tokens like `(def` or
  ` [{` are out of reach for B.
- Example canonical tokenization:
  `'(def' 'n' ' f' ' [' 'x' ']' ' (' 'let' ' [{' ':' 'keys' … ' (+' ' a' ' (' 'inc' ' b' '))))'`
- Token counts on a 5-line handler fn:

  | format | canonical | split-delims (` ?[()\[\]{}]`) |
  |---|---|---|
  | formatted | 77 | 95 |
  | one line | 73 | 87 |
  | minimal (no space next to delimiters) | 67 | 87 |

  → one-line is the sweet spot; "minimal" creates *more* glued tokens (`[user`, `(q`, `](`) — do
  not test it. Full isolation `[()\[\]{}]` (no space kept) costs ~+38–42%.

### 3.2 oMLX capabilities (repo jundot/omlx, main @ `99817e0`; Frank's build is main + PR #6108 — verify paths still match)

- **Grammar-constrained decoding** per request: OpenAI-compatible `structured_outputs`
  (`json` | `regex` | `choice` | `grammar` EBNF/GBNF), also top-level alias `guided_grammar`
  (`omlx/api/openai_models.py`). Backend: xgrammar — requires `omlx[grammar]` /
  `brew reinstall omlx --with-grammar`.
- Qwen4: `compile_qwen4_grammar` (`omlx/api/grammar.py`) wraps the grammar in a structural tag:
  unconstrained until `</think>`, constrained after.
- Grammar + speculative decoding: grammar processor supports rollback; **batch** Lightning MTP is
  disabled with grammar ("single-request only"), single-request MTP stays eligible; the vlm_mtp
  path keeps grammar on the plain BatchGenerator. **Unknown:** what the DFlash2 path does with
  grammar requests — measure.
- **`logit_bias`** per request, capped at **300 entries** (`_MAX_LOGIT_BIAS_ENTRIES` in
  `omlx/server.py`); value −100 = ban, softer values = nudge.
- **`suppress_tokens` in the model's `generation_config.json`**: loaded once at model load
  (`_load_model_suppress_tokens` in `omlx/scheduler.py`), applied to every request as −inf,
  **no entry cap**, also applied on the MTP sampler path.
- No plugin system, no token-ID prompt input (prompts are text). `/v1/tokenize` and
  `/v1/detokenize` exist — use them to verify tokenizer patches against the *running* server.
  Check request field names in `omlx/api/openai_models.py` (TokenizeRequest).
- Per-model setting `trust_remote_code` (default False) allows `tokenization_*.py` from the model
  folder → the only hook for Phase 4.

## 4. Variants

| id | name | input tokenization | output constraint | how |
|---|---|---|---|---|
| A | baseline | canonical | none | original model |
| A1 | baseline one-line | canonical, one-line input | none | original model, condensed prompt + "emit one line" |
| B | gentle nudge | canonical | soft `logit_bias` (e.g. −3) on delimiter-only runs (≤300) | original model |
| C | split + suppress | patched pre-tokenizer ` ?[()\[\]{}]` | `suppress_tokens` bans merged-delimiter tokens | cloned model |
| C1 | split + suppress, one-line | as C + one-line input | as C | cloned model |
| D | grammar | canonical | `structured_outputs.grammar` = one Clojure form | original model |

Run thinking **off** for all variants first (editor should be fast). If time permits, rerun the
best two with thinking on.

## 5. Phase 1 — inspect the real tokenizer

1. Find the Qwen4 model folder oMLX serves (mlx-community oQ6e-mtp). Read oMLX's model settings
   to locate it. Record path + tokenizer.json sha256 in `results/env.md`, plus oMLX commit,
   PR #6108 status, and whether MTP / DFlash2 are enabled.
2. Run `scripts/inspect_delims.py <model>/tokenizer.json` (below). Record counts and sample
   tokenizations in `results/phase1.md`.
3. If Qwen4's counts differ a lot from Qwen3's (e.g. no merged runs at all), stop and report —
   the experiment premise changes.

```python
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
```

## 6. Phase 2 — build the variant model (C) and verify

1. `cp -cR <orig-model> <models-dir>/<name>-cljdelim` (APFS clone). Register it in oMLX as a
   separate model; copy the original's model settings (MTP/DFlash etc.) so only tokenization differs.
2. Patch the clone's `tokenizer.json` with `scripts/patch_tokenizer.py` (below). Keep the
   original pre_tokenizer as the second element of the Sequence.
3. Add `suppress_tokens` to the clone's `generation_config.json` = `merged_delim_ids.json`
   (merge with any existing `suppress_tokens`; never suppress special/control tokens such as
   `<think>`, `</think>`, EOS, tool-call markers — the script above already excludes added tokens,
   but double-check none of the IDs are special).
4. Restart/reload oMLX. Verify via the running server:
   - `/v1/tokenize` on the sample (with token strings) → each delimiter is its own token
     (` (` with leading space allowed).
   - `/v1/detokenize` round-trips exactly.
   - A trivial chat request still works, thinking on and off (the `</think>` handling must still
     parse — Frank has seen think-tag parsing bugs, see oMLX issue #5969).
   - Check the oMLX log: is MTP / DFlash still active for the clone?

```python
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
```

Note: the tokenizer cannot tell structural delimiters from ones inside strings/char literals —
`"x (y)"` gets split too. That is accepted for Phase 3; Phase 4 addresses it.

## 7. Phase 3 — the experiment

### 7.1 Task corpus (`tasks/*.edn`)

25–30 edit tasks on real, testable code from Frank's repos (good candidates: `uuidv7.cljc`,
`canonical-edn`, `signet` — pure functions with tests). Each task:

```clojure
{:id :uuid-01
 :repo "uuidv7.cljc" :ns my.ns :var 'some-fn      ; target top-level form, addressed by name
 :instruction "…one concrete change…"
 :check {:type :tests :cmd "bb test"}             ; or {:type :eval :expr '(= … …)}
 :kind #{:small :deep-nesting :long-form}}        ; tag for analysis
```

Mix: ~1/3 small edits, ~1/3 deep nesting (≥5 levels — where closing runs occur), ~1/3 long forms
(≥40 lines). Write the instructions so a correct answer is checkable by tests/eval.

### 7.2 Editor prompt

- System prompt: fixed text (identical for all requests → prefix cache). Rules: output exactly one
  top-level Clojure form, no prose, no code fences; keep the var name; for one-line variants, "emit
  the form on a single line".
- User message: ns aliases line (from the `ns` form) + target form + instruction.
- **One-line conversion** (A1, C1): use rewrite-clj to collapse whitespace/newline nodes to a single
  space. **Line comments (`;`) must be removed or the rest of the line gets commented out**;
  `#_` forms can stay. Verify the condensed form reads back equal (`=` on sexprs) to the original.

### 7.3 Harness (`scripts/run.clj`, Babashka)

For each variant × task × N samples (N=3; temperature 0.6 + one greedy run at 0 — record both):

1. Call oMLX chat completions (`127.0.0.1:8123`), recording `usage` (prompt / completion / cached
   tokens if reported), wall time, and tok/s. Variant B: add `logit_bias` from
   `bias_delim_ids.json` (already truncated to the 300-entry cap; value −3). Variant D: add
   `structured_outputs: {grammar: …}` with the grammar in 7.4.
2. Strip any stray fences; parse with edamame → record `:parses?`, `:single-form?`,
   `:delims-balanced?`.
3. Splice into a temp copy of the namespace with rewrite-clj (replace the form by name).
4. Validate: load the ns in a fresh bb/SCI process and run the task's check. Record
   `:evals?`, `:check-pass?`, error message.
5. Append one EDN map per run to `results/runs.edn` (append-only, so partial runs survive).

Also log per variant whether MTP/DFlash was active (from oMLX logs) and, if Frank's
`bb-llm-monitor` is running, note its tok/s readings.

### 7.4 Grammar for variant D (untested sketch — fix syntax to xgrammar's EBNF dialect)

```
root     ::= ws form ws
form     ::= list | vector | map | set | anonfn | rcond | string | regex | char | prefixed | atom
list     ::= "(" items ")"
vector   ::= "[" items "]"
map      ::= "{" items "}"
set      ::= "#{" items "}"
anonfn   ::= "#(" items ")"
rcond    ::= ("#?(" | "#?@(") items ")"
items    ::= (ws form)* ws
prefixed ::= ("'" | "`" | "~@" | "~" | "@" | "^" | "#'" | "#_") ws form
string   ::= "\"" ( [^"\\] | "\\" [^] )* "\""
regex    ::= "#\"" ( [^"\\] | "\\" [^] )* "\""
char     ::= "\\" ( [a-z] [a-z0-9]* | [^ \t\n\r] )
atom     ::= [^ \t\n\r,()\[\]{}"\\;@^`~]+
ws       ::= ( [ \t\n\r,] | ";" [^\n]* "\n" )*
```

Test the grammar alone first: a few requests, confirm output always parses as exactly one form,
and that thinking-on requests still think freely before `</think>`.

### 7.5 Report (`results/report.md`)

Per variant, overall and per `:kind`:

- first-try `:check-pass?` rate (primary metric), `:evals?` rate, delimiter-error rate
- mean completion tokens, wall time per edit, tok/s, speculative decoding active (y/n)
- a short honest conclusion per hypothesis H1–H3, including "no measurable effect" if that's
  what the data says; note sample-size limits (30 tasks × 3 samples is small — report raw counts,
  not just percentages)

## 8. Phase 4 (optional, only if C clearly beats A)

Lexer-aware delimiter isolation so delimiters inside strings/chars stay canonical:

- In a second clone, add `tokenization_clj.py`: subclass the model's fast tokenizer; before
  encoding, insert `\x00` around **structural** delimiters only (Clojure lexer: skip strings,
  regexes, char literals, comments), encode, then drop the `\x00` token ID(s). Point
  `tokenizer_config.json` `auto_map` at it; enable `trust_remote_code` for that clone only.
- Pitfalls: override every encode path (`__call__` → `_encode_plus` / `_batch_encode_plus`,
  `apply_chat_template(tokenize=True)`); oMLX also uses the raw `tokenizers` lib in
  `omlx/utils/tokenizer.py` — confirm that isn't used for prompt encoding. The lexer sees the whole
  chat prompt including prose: only isolate inside a marked code region (e.g. fenced block or a
  sentinel the harness inserts).
- Verify via `/v1/tokenize` exactly as in Phase 2, then rerun the best Phase 3 variant against it.

## 9. Open questions to answer along the way

- Does Qwen4's tokenizer merge delimiters as much as Qwen3's?
- Does DFlash2 stay active with grammar requests and with the patched tokenizer? Acceptance rate?
- Does the model degrade with non-canonical (split) tokenization — any weirdness in prose/thinking?
- Does the oMLX prefix cache report cached tokens for the fixed system prompt?

## 10. Done when

`results/report.md` answers H1–H3 with numbers, `results/runs.edn` holds the raw data, the
original model folder and oMLX config are untouched, and everything is committed and pushed.
