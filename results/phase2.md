# Phase 2 — variant model C (cljdelim) and experiment server (2026-12-13)

## Clone

- `~/.omlx-exp/models/Qwen4-35B-A3B-oQ6e-mtp-cljdelim`: APFS clone (`cp -cRp`) of the original;
  free disk unchanged. `.cache/` (HF download metadata) removed from the clone only.
- Patched by `scripts/patch_qwen4_clone.py` (refuses paths under `~/.omlx/models`):
  1. `tokenization_qwen4.py`: two-line change to `pat_str`, CRLF endings kept:
     - prepend ` ?[()\[\]{}]|`
     - drop the delimiters from the punctuation clause: ` ?[^\s\p{L}\p{M}\p{N}()\[\]{}]+[\r\n]*`
  2. `tokenizer_config.json`: same change to `pretokenize_regex`, kept consistent (the class doesn't read it)
  3. `generation_config.json`: `suppress_tokens` = the 4,275 merged-delimiter IDs (all < 248044;
     none are eos/bos/pad; `<think>`/`</think>` = 248068/248069 aren't in the list)
- Verified offline through `transformers` `AutoTokenizer(trust_remote_code=True)` with the dev
  `.venv` (needs `omlx._torch_stub` for the xgrammar import): every delimiter is one token, exact
  round-trip, the encoder never produces a suppressed ID.
- Original model files: sha256 unchanged (see `env.md`), `generation_config.json` mtime still 2026-12-04.

## Fix to the Phase 1 split (affects `phase1.md` numbers)

Prepending the split alone is not enough with tiktoken. It applies one alternation, so a match that
starts on a non-delimiter character still swallows delimiters through the punctuation clause:
`"]`, ` #(`, ` %)`, ` #{`, ` @(`, `.)` survived. Variant C would then ban on output tokens that
its own input still uses. Fixed in all scripts; Phase 1 rerun:

- sample table unchanged (49/59, 45/55, 42/55)
- corpus split cost **+7.6%** (was +5.5%); merged tokens left after split: **0**

## Experiment server

- `scripts/exp-server.sh start|stop|status`: `~/Development/omlx-909f3e61` build, `127.0.0.1:8125`,
  base path `~/.omlx-exp` (settings copied from `~/.omlx-dev`; the sources are untouched).
- Model dirs: `~/.omlx/models` (original, read-only) + `~/.omlx-exp/models` (clone). The clone
  isn't visible to the app or the dev server.
- Qwen4 settings identical to dev (MTP on, DFlash off, `trust_remote_code` on); the clone has a copy.

## Still to verify (needs the server up)

- [x] `/v1/tokenize` + `/v1/detokenize` on the clone: every delimiter split, exact round-trip;
  on the same server the original stays canonical
- [x] log line `Loaded 4275 suppress token(s)` for the clone (VLM engine finds `generation_config`)
- [x] chat with thinking on and off: protocol works (reasoning and content split correctly on
  PR #6108 head `909f3e61`), but output quality degrades badly; see "First smoke test"
- [x] MTP active for the clone (log: `Qwen4-Exp Lightning MTP enabled`, `MTP path activated`)
- [x] `logit_bias` accepted on 8125 (variant B): it changes the output, see below
- Prefix cache reports `cached_tokens` (71 of 76 on a repeated system prompt)

## First smoke test (n=1 per cell, temperature 0, `scripts/chat_check.py`)

Task: `(defn area [{:keys [w h]}] (* w h))` + "return nil when w or h is nil".

| variant                          | think | output                                                                | MTP accept |
| -------------------------------- | ----- | --------------------------------------------------------------------- | ---------- |
| A original                       | off   | `(defn area [{:keys [w h]}] (when (and w h) (* w h)))` correct        | 86%        |
| A original                       | on    | same, correct; 87 reasoning tokens                                    | 78%        |
| original + `logit_bias` −100 (128) | off | `… h (:h m) (when (and w h) (* w h)')))`: missing `]`, stray `'`      | 68%        |
| original + `logit_bias` −100 (128) | on  | ends at `(* w h)`, closers missing; 659 reasoning tokens              | 79%        |
| C clone                          | off   | `(when-let [w (-> % :w) h (-> % :h) ] (area { :w w :h h } ) )` wrong  | 33%        |
| C clone                          | on    | reasoning loops ("— simpler: …") until the 1500-token cap             | 77%        |
| C0 clone (split, no ban)         | off   | wrong form, then "Hmm, let me reconsider." + correct form: breaks format | 82%     |
| C0 clone (split, no ban)         | on    | correct; 82 reasoning tokens                                          | 80%        |

Reading (anecdotal, one prompt): the model seems to rely on the merged closing runs to close
forms. Banning them, even with canonical input, already gives unbalanced output. The clone adds
out-of-distribution input on top. In C the input effect and the output-ban effect are confounded,
hence variant C0 (see Decisions). B with the handoff's soft −3 is untested so far.

## Open questions

- Memory: the dev server on 8124 holds Qwen4 (51 GB) and only ~37% of RAM is free. A second
  Qwen4 on 8125 would swap. Unload the model on 8124, or stop 8124, while the experiment runs?
  → Resolved, see Decisions.

## Decisions

- 2026-12-13: Unloaded Qwen4 on 8124 (admin unload API) and started 8125. 8124 keeps running and
  reloads Qwen4 on its next request, so don't use 8124 while 8125 has a model loaded.
- 2026-12-13: Add variant C0 = split input, **no** `suppress_tokens` (second clone
  `…-cljdelim-nosup`), to separate the input effect from the output-ban effect seen in C.
