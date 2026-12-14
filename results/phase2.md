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

- [ ] `/v1/tokenize` + `/v1/detokenize` on the clone
- [ ] log line `Loaded 4275 suppress token(s)` for the clone (VLM engine finds `generation_config`)
- [ ] chat with thinking on and off still works (think-tag parsing, #5969)
- [ ] MTP active for the clone (log)
- [ ] `logit_bias` accepted on 8125 (variant B)

## Open questions

- Memory: the dev server on 8124 holds Qwen4 (51 GB) and only ~37% of RAM is free. A second
  Qwen4 on 8125 would swap. Unload the model on 8124, or stop 8124, while the experiment runs?
