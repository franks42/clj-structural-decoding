# Environment (recorded 2026-12-13, Phase 1)

## Model

- Served model: `Qwen4-35B-A3B-oQ6e-mtp`
- Folder: `/Users/franksiebenlist/.omlx/models/mlx-community/Qwen4-35B-A3B-oQ6e-mtp`
- **No `tokenizer.json`.** Tokenizer = `tiktoken.model` (248,044 base BPE ranks) + remote-code
  class `tokenization_qwen4.Qwen4Tokenizer` (`auto_map` in `tokenizer_config.json`). The
  pre-tokenizer regex is the hardcoded class attribute `pat_str`; `pretokenize_regex` in
  `tokenizer_config.json` duplicates it but is not read by the class.
- Vocab: 248,044 base + 276 special/reserved = 248,320 (the class hard-checks this size).
- `generation_config.json`: no `suppress_tokens`; eos `[248046, 248044]`.

| file                    | sha256                                                             |
| ----------------------- | ------------------------------------------------------------------ |
| `tiktoken.model`        | `0962a705e31bbe4a227efd28017240ad97378a5aeb16ea0fa0b818048dda7315` |
| `tokenization_qwen4.py` | `ce4252e2cbc736892abbb28b20270c3aa72246c42699367d926de1128e6eaa18` |
| `tokenizer_config.json` | `905ca410d792e6ac350c8b3047f49ea51ab5e9a2e83f054226a68cf458112d15` |

- DFlash2 drafter present: `/Users/franksiebenlist/.omlx/models/RadixArk/Qwen4-35B-A3B-Dflash2`.

## oMLX installs

Two servers share the same model dir (`~/.omlx/models`):

| install        | base path     | port | code                                        | status 2026-12-13           |
| -------------- | ------------- | ---- | ------------------------------------------- | --------------------------- |
| oMLX.app 0.8.5 | `~/.omlx`     | 8123 | app bundle, build `261204110725-macos26-27` | down (last log 2026-12-04)  |
| dev            | `~/.omlx-dev` | 8124 | `~/Development/omlx`, branch `fix-5969`     | up again 2026-12-13         |

- ~~Dev code: PR head `909f3e61` … (likely)~~ — wrong guess. Confirmed 2026-12-13 from the
  server process cwd: `~/Development/omlx`, branch `fix-5969` = main `7ddbe4bc` (2026-12-07) plus
  uncommitted think-tag changes (`thinking.py`, `engine/*.py`, `request.py`). It has
  `compile_qwen4_grammar` but **no `logit_bias`**. The `909f3e61` checkout (PR head on main
  `5872dbca`, 2026-12-11) has both, but it isn't the one running.
- `/v1/tokenize` on 8124 matches the offline tiktoken tokenization exactly
  (`(let` `Ġ[{` `:` `keys` … `]}` … `)))`).
- PR #6108 "fix(thinking): split channels on real think tokens, not quoted text": OPEN, head
  `909f3e61`. Older checkout `~/Development/omlx-6108` (`5dd2599b`, base `8572d09a`, 2026-12-08)
  predates `logit_bias`.
- The handoff's reference commit `99817e0` is not in the local clones.
- `bb-llm-monitor` watches port 8124 (the dev server).

## Model settings for Qwen4 (same in both installs)

| setting                  | value                                                     |
| ------------------------ | --------------------------------------------------------- |
| `mtp_enabled`            | true                                                      |
| `dflash_enabled`         | false                                                     |
| `trust_remote_code`      | **true** (required: the tokenizer is remote code)         |
| `guided_grammar_enabled` | false (only the model-default grammar; requests still can) |

## Handoff §3.2 code references, checked

| claim                                              | app 0.8.5 | dev `909f3e61`             |
| -------------------------------------------------- | --------- | -------------------------- |
| `structured_outputs` / `guided_grammar` request    | yes       | yes                        |
| `compile_qwen4_grammar` in `omlx/api/grammar.py`   | no        | yes (line 116)             |
| `logit_bias`, `_MAX_LOGIT_BIAS_ENTRIES = 300`      | **no** — field silently ignored | yes (added in #6285) |

(The column above is the `909f3e61` checkout. The running `fix-5969` server matches it on every
row except `logit_bias`, which it lacks, like the app.)
| `_load_model_suppress_tokens` in `scheduler.py`    | yes       | yes                        |
| `/v1/tokenize` with `return_token_strs`            | yes       | yes                        |
| xgrammar installed                                 | 0.2.9 (bundled) | yes (dev `.venv`)    |
