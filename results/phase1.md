# Phase 1 — Qwen4 tokenizer inspection (2026-12-13)

Scripts: `scripts/inspect_delims_tiktoken.py` (Qwen4 replacement for `inspect_delims.py`, which
assumes a `tokenizer.json` that Qwen4 doesn't have) and `scripts/corpus_delims.py`.
Raw output: `results/phase1/output.txt`, `results/phase1/corpus.txt`.
ID lists: `results/phase1/{merged,pure,bias}_delim_ids.json` (base-vocab IDs only, so no
special/control tokens by construction: all specials are ≥ 248044).

## Vocabulary counts (same definition as the handoff)

| metric                               | Qwen3 (handoff) | Qwen4         |
| ------------------------------------ | --------------- | ------------- |
| merged-delimiter tokens              | 5,339           | 4,275         |
| delimiter-only runs                  | 367             | 128           |
| of which without whitespace          | 87              | 87            |
| fits the 300-entry `logit_bias` cap? | no (300 of 367) | yes (all 128) |

All 12 allowed single-delimiter tokens exist (`(` … `}` and ` (` … ` }`).
Longest bare runs: `)((((`, `())))`, `()))`, `))))`, `((((`, `}}{{` …
Mixed merges include `(def`, `(de`, ` (:`, ` {:`, ` (=`, ` [:`, ` #(`, `("`, `"]`, `).`, `),`.

## Sample (5-line handler)

Canonical:
`'(def' 'n' ' handler' ' [{' ':' 'keys' … ' (:' 'email' ' params' '))]' … ' [:' 'id' ' :' 'name' '])' '}))'`

Split (` ?[()\[\]{}]` prepended to `pat_str`): every delimiter is its own token; round-trips exactly.

| format    | canonical | split-delims |
| --------- | --------- | ------------ |
| formatted | 49        | 59 (+20%)    |
| one line  | 45        | 55 (+22%)    |
| minimal   | 42        | 55 (+31%)    |

Same shape as Qwen3: one-line saves ~8%; "minimal" gains nothing once split. Absolute counts are
lower than the handoff's Qwen3 numbers.

## Real code (uuidv7.cljc, canonical-edn, signet — 89 .clj/.cljc/.cljs/.edn files)

- 322,010 tokens canonical → ~~339,819 split (+5.5%)~~ 346,327 split (**+7.6%** over whole files,
  incl. strings/docstrings/EDN). Corrected after the split-regex fix described in `phase2.md`.
- 48,387 delimiter-bearing tokens, **43.1% merged**; 8,130 are pure delimiter runs
- Top merges: `))` 2503, `)))` 1552, ` (:` 1345, `"]` 1333, ` {:` 1235, ` (=` 963, `(def` 917,
  `))))` 899, `)]` 762, `")` 603

## Verdict

Qwen4 merges delimiters about as much as Qwen3, so the experiment premise holds; no reason to
stop. Continue to Phase 2 with the changes below.

## Consequences for the plan

1. **Phase 2 patch target changes.** No `tokenizer.json` to patch, so `patch_tokenizer.py` doesn't
   apply. Equivalent: in the clone, edit `tokenization_qwen4.py` to prepend ` ?[()\[\]{}]|` to
   `pat_str` (that's exactly what this phase measured). `trust_remote_code` is already on for the
   original Qwen4 (the tokenizer needs it); the clone needs it too. The handoff's "only on the
   clone" rule can't hold literally for Qwen4 — no change made to the original.
2. **Variant B needs the dev build.** oMLX.app 0.8.5 has no `logit_bias`; it silently drops the
   field, so B would quietly equal A. The dev build (`909f3e61`, port 8124) has it. The B list
   now covers all 128 delimiter-only runs.
3. **Use the dev server (8124) for all variants** so they share one code base: it has
   `logit_bias`, `compile_qwen4_grammar` and the #6108 think-tag fixes.
4. **DFlash is off** for Qwen4 in both configs (`dflash_enabled: false`); MTP is on. The DFlash2
   drafter is downloaded. Measuring DFlash means enabling it, for the clone at least.

## Open questions

- Which server should the experiment use: the dev build on 8124 (my recommendation) or the app on 8123?
- OK to keep `trust_remote_code` on for the clone? It has to be on for any Qwen4 copy; the
  handoff's rule assumed a `tokenizer.json` model.
- Test DFlash2 as well (enable on the clone + a baseline copy), or MTP only?
- Update 2026-12-13: the server now on 8124 is `~/Development/omlx` branch `fix-5969` (main
  2026-12-07), **not** `909f3e61`, and it has no `logit_bias` (see `env.md`). Items 2–3 above
  assumed `909f3e61`. For variant B: run the experiment on a `909f3e61` server, drop B, or
  rebase `fix-5969` onto main ≥ #6285?

## Decisions

- 2026-12-13: Run all variants on a `909f3e61` server (PR #6108 head on main `5872dbca`), because it has `logit_bias` plus the think-tag fixes.
- 2026-12-13: Keep `trust_remote_code` on for the clone, because the Qwen4 tokenizer is remote code and won't load without it.
- 2026-12-13: MTP only, no DFlash2. That keeps the comparison to one speculative decoding path.
