# Report: delimiter tokenization & constrained decoding (Qwen4, local oMLX)

Run of 2026-12-13, thinking off. 31 tasks × 4 samples (1 greedy + 3 at temperature 0.6) × 7
variants = 868 requests. Raw data: `results/runs.edn`. Tables: `bb scripts/report.clj`.
Server: oMLX `909f3e61` (PR #6108 head) on 127.0.0.1:8125, MTP on, DFlash off.

## Variants

| variant | what                                                                                  |
| ------- | ------------------------------------------------------------------------------------- |
| A       | baseline, original model                                                              |
| A1      | baseline, form given and asked for on one line                                        |
| B       | `logit_bias` −3 on the 128 pure delimiter-run tokens (`))`, `}))`, …)                 |
| D       | grammar: exactly one balanced form (`scripts/clojure-form.ebnf`)                      |
| C       | clone: split tokenizer (one token per delimiter) + `suppress_tokens` on all 4,275 merged |
| C1      | C with one-line input/output                                                          |
| C0      | split tokenizer only, no output ban (separates input effect from ban effect)          |

## Quality, all samples

| variant | check pass    | evals         | parses         | delim error   | single form    | hit token cap |
| ------- | ------------- | ------------- | -------------- | ------------- | -------------- | ------------- |
| A       | 103/124 (83%) | 118/124 (95%) | 122/124 (98%)  | 1/124 (1%)    | 119/124 (96%)  | 0/124         |
| A1      | 108/124 (87%) | 116/124 (94%) | 117/124 (94%)  | 6/124 (5%)    | 117/124 (94%)  | 0/124         |
| B       | 109/124 (88%) | 118/124 (95%) | 122/124 (98%)  | 2/124 (2%)    | 120/124 (97%)  | 0/124         |
| D       | 108/124 (87%) | 121/124 (98%) | 124/124 (100%) | 0/124 (0%)    | 124/124 (100%) | 0/124         |
| C       | 6/124 (5%)    | 9/124 (7%)    | 19/124 (15%)   | 108/124 (87%) | 15/124 (12%)   | 64/124 (52%)  |
| C1      | 7/124 (6%)    | 9/124 (7%)    | 18/124 (15%)   | 99/124 (80%)  | 17/124 (14%)   | 61/124 (49%)  |
| C0      | 65/124 (52%)  | 85/124 (69%)  | 99/124 (80%)   | 22/124 (18%)  | 97/124 (78%)   | 0/124         |

Greedy only (n = 31): A 26, A1 27, B 27, D 27, C 2, C1 2, C0 17 check passes.

## Quality per kind (check pass)

| variant | small (n=40) | deep-nesting (n=64) | long-form (n=48) |
| ------- | ------------ | ------------------- | ---------------- |
| A       | 35 (88%)     | 51 (80%)            | 36 (75%)         |
| A1      | 39 (98%)     | 58 (91%)            | 33 (69%)         |
| B       | 38 (95%)     | 54 (84%)            | 36 (75%)         |
| D       | 37 (93%)     | 54 (84%)            | 38 (79%)         |
| C       | 1 (3%)       | 5 (8%)              | 1 (2%)           |
| C1      | 3 (8%)       | 4 (6%)              | 0 (0%)           |
| C0      | 29 (73%)     | 32 (50%)            | 6 (13%)          |

Delimiter errors on long forms: A 0/48, A1 6/48, B 2/48, D 0/48, C0 19/48.
"Long" means ≥ 30 lines (the repos have few forms over 40; the longest task is 88 lines).

## Cost (means per request)

| variant | prompt tok | cached tok | out tok | out tok (no cap) | wall s | tok/s | tok/cycle | MTP accept | copy accept |
| ------- | ---------- | ---------- | ------- | ---------------- | ------ | ----- | --------- | ---------- | ----------- |
| A       | 514        | 415        | 390     | 390              | 2.6    | 160   | 6.0       | 81%        | 92%         |
| A1      | 443        | 352        | 300     | 300              | 1.8    | 178   | 6.6       | 93%        | 94%         |
| B       | 514        | 439        | 387     | 387              | 2.5    | 167   | 6.4       | 91%        | 92%         |
| D       | 514        | 509        | 373     | 373              | 2.5    | 152   | 5.9       | 80%        | 93%         |
| C       | 539        | 434        | 2357    | 501              | 16.6   | 140   | 5.0       | 90%        | 91%         |
| C1      | 467        | 371        | 2195    | 355              | 14.0   | 152   | 6.2       | 93%        | 96%         |
| C0      | 539        | 434        | 366     | 366              | 3.0    | 138   | 3.5       | 83%        | 77%         |

MTP was active on all 868 requests, including grammar (D) and the patched clones.

## Thermal throttling (speed numbers are rough)

The Mac was thermally throttled for most of the run (`llm-mon`: thermal heavy, CPU ~74 °C,
GPU ~75 °C, 48–62 W; per-minute log in `results/thermal-thinkoff.tsv`). Memory pressure stayed
normal and swap traffic was 0 throughout.

| variant | ran (local time) | thermal during the run                          |
| ------- | ---------------- | ----------------------------------------------- |
| A       | 18:09–18:15      | throttled from 18:10:46                         |
| A1      | 18:15–18:20      | throttled until 18:16:39, then moderate         |
| B       | 18:20–18:26      | moderate, throttled from 18:22:30               |
| D       | 18:26–18:32      | throttled                                       |
| C       | 18:32–19:07      | throttled                                       |
| C1      | 19:07–19:36      | throttled                                       |
| C0      | 19:36–19:43      | throttled                                       |

Effect on the results:

- Pass/fail, parse and delimiter numbers are not affected by heat.
- Token counts, tok/cycle and acceptance rates are not affected by heat.
- tok/s and wall time are affected, unevenly: A1 and B partly ran unthrottled, later variants
  did not. Differences under ~15% in tok/s should not be read as real.

## Conclusions

### H1: one token per delimiter — rejected

Forcing one token per delimiter, without retraining, makes the model much worse, not better.

- With the output ban (C, C1), check pass falls from 83% to 5–6%, delimiter errors rise from 1
  to 99–108 of 124, and half the requests run to the 4,096-token cap.
- Typical failure: the model drops a delimiter exactly where the original tokenizer would have
  used a merged token, e.g. `tagged(bytes/inst/uuid)=10.` comes out as `…uuid=10.`, and then
  it cannot recover the balance.
- With split input but no ban (C0), it is still clearly worse than A: 65/124 against 103/124,
  22 delimiter errors against 1, and the damage grows with length (long forms 6/48 against
  36/48). So the non-canonical input alone hurts; the ban makes it much worse.
- C0's MTP drafts also suffer: copy acceptance falls from 92% to 77%, tok/cycle from 6.0 to 3.5.

The model has learned Clojure through the merged tokens. Phase 4 (a smarter split tokenizer)
was conditional on C beating A, so it is not started.

### H2: one-line input — mixed

- It saves tokens: 23% fewer output tokens (300 against 390), 14% fewer prompt tokens, and
  higher MTP acceptance (93% against 81%).
- Quality overall is about the same as A (108 against 103 of 124, within noise).
- But it is worse on long forms: 33/48 against 36/48 check pass and 6/48 against 0/48
  delimiter errors, and it fails one long task completely (cedn-20, 0/4 against 4/4).
- It is better on small and deep-nesting forms (97 against 86 of 104). This may be noise.

Usable for short forms; for long forms keep the original layout.

### H3: grammar-constrained decoding — confirmed, but there was little to fix

- D produced 0 unbalanced outputs and 124/124 parsed, single forms. A had 1 delimiter error
  and 2 unparseable outputs in 124, so the baseline was already close.
- Check pass is 108/124 against 103/124 (within noise).
- Speed cost is negligible with the balance-only grammar: same out tokens, 2.5 s per edit.
  The handoff's full Clojure grammar cost 251 ms per token and was not usable
  (`results/grammar-speed.md`).
- The grammar only enforces one balanced form with correct strings/chars/comments; it does
  not check Clojure syntax beyond that.

### B: soft bias on delimiter runs

109/124 check pass and 2 delimiter errors, against 103 and 1 for A: no measurable effect. The
higher MTP acceptance (91% against 81%) is real in the data, cause unclear.

## Refactor first (R, R1, R2), long forms

Follow-up run, 2026-12-13, on the dev server (127.0.0.1:8124, `fix-5969` build, MTP on), the 12
long-form tasks × 4 samples. A was rerun there as the baseline. Raw data:
`results/runs-refactor.edn`.

| variant | what                                                                                       |
| ------- | ------------------------------------------------------------------------------------------ |
| A       | direct edit of the whole form (baseline)                                                   |
| R       | refactor into small helpers; accept only if task asserts + repo test suite are unchanged; then edit, replying with only the changed/added forms; if the refactor is rejected, fall back to A |
| R1      | R's accepted refactors, edit step in one-line form (one form per line)                     |
| R2      | R plus up to 2 repair rounds for a rejected refactor (feedback: new clj-kondo errors, else the test difference) |

| variant | check pass | parses | refactor accepted | passes via refactor | fallbacks (pass) | out tokens | wall s |
| ------- | ---------- | ------ | ----------------- | ------------------- | ---------------- | ---------- | ------ |
| A       | 35/48      | 44/48  | –                 | –                   | –                | 693        | 2.8    |
| R       | 38/48      | 47/48  | 26/48             | 19/26               | 22 (19)          | 1,370      | 9.4    |
| R2      | 38/48      | 47/48  | 37/48             | 29/37               | 11 (9)           | 1,916      | 12.3   |

On the 26 refactors R accepted (same task and sample):

| variant | check pass | edit tokens | edit wall s |
| ------- | ---------- | ----------- | ----------- |
| A       | 17/26      | –           | –           |
| R       | 19/26      | 348         | –           |
| R1      | 23/26      | 309         | 2.0         |

Per task (check pass out of 4):

| task    | A | R | R2 | refactor accepted R / R2 |
| ------- | - | - | -- | ------------------------ |
| cedn-02 | 4 | 4 | 4  | 0 / 4                    |
| cedn-06 | 3 | 3 | 3  | 1 / 2                    |
| cedn-07 | 4 | 4 | 4  | 1 / 2                    |
| cedn-08 | 4 | 4 | 4  | 1 / 1                    |
| cedn-09 | 2 | 3 | 3  | 3 / 3                    |
| cedn-10 | 4 | 3 | 3  | 2 / 4                    |
| cedn-11 | 4 | 4 | 4  | 1 / 3                    |
| cedn-14 | 4 | 2 | 2  | 4 / 4                    |
| cedn-20 | 4 | 4 | 4  | 4 / 4                    |
| uuid-04 | 1 | 3 | 3  | 3 / 3                    |
| uuid-06 | 0 | 1 | 1  | 3 / 4                    |
| uuid-07 | 1 | 3 | 3  | 3 / 3                    |

R2 repair loop (22 rejected refactors):

- 11 became acceptable, 9 of them after one round; 10 of those 11 then passed the edit check.
- By first problem: clj-kondo errors 6 of 11 repaired, behavior differences 5 of 11.
- Typical clj-kondo case: one extra `)` after a `\"` character literal (cedn-06: `(.append sb \")))`).
- Repair requests keep only the latest attempt and its feedback (earlier rounds dropped): mean
  2,044 prompt tokens per round, 1,153 of them cached, 900 output tokens.

### Conclusions

- Refactor-first helps where the direct edit struggles: on the three hard uuidv7 tasks A passes
  2/12, R 7/12. Overall the gain is small (38 against 35 of 48) because most long-form tasks
  already pass 4/4 directly.
- It can also hurt: on cedn-14 the refactor was accepted 4/4 but the edit then passed only 2/4
  (A 4/4).
- One-line edits on the refactored pieces (R1) are the best combination in this data: 23/26
  against 17/26 for A on the same samples, with ~310 edit tokens and ~2 s per edit. This matches
  H2: one-line form works for short forms.
- The repair loop raises accepted refactors from 26 to 37 of 48, but end-to-end check pass stays
  at 38: the rescued refactors replace direct-edit fallbacks that were already passing.
- Cost: R takes ~3.4× the wall time of A, R2 ~4.4×, mostly the refactor call. In an agent the
  refactor is a one-time cost per function; later edits run against the small pieces.
- A behavior-checked refactor needs a test suite that exercises the function; the repo's suite
  plus the task asserts served as that check here.
- Speed numbers are rough again: `results/thermal-refactor.tsv` shows thermal heavy/throttled
  for 16 of 18 logged minutes.
- Harness bugs found and fixed during this run: groups spliced into a reader-conditional branch
  (cedn-10/11) were invalid Clojure, so those R records were redone (old ones in
  `results/runs-refactor-invalid.edn`); the first R2 run's records were lost to a file-rewrite
  bug and R2 was rerun with the shorter repair context.

## Strict judge (hidden check + repo suite + clj-kondo)

The hidden task asserts only test the new behavior, and they only run on the JVM (bb). The strict
judge (`bb scripts/run.clj strict`, no model calls) also requires:

- the repo test suite is no worse than with the reference solution (8 of the 12 long-form
  instructions deliberately change tested behavior, so the bar is the reference, not the original);
- no new clj-kondo errors. clj-kondo lints `.cljc` for both platforms.

| variant | hidden check | strict |
| ------- | ------------ | ------ |
| A       | 35/48        | 32/48  |
| R       | 38/48        | 34/48  |
| R2      | 38/48        | 34/48  |
| R1      | 23/26        | 22/26  |

Main difference: cedn-06 edits that add `#?(:clj (ratio? value))` as a `cond` test followed by a
plain expression. On ClojureScript the test disappears and `cond` gets an odd number of forms, a
compile error the JVM-only checks cannot see (A, R, R2: 3 samples each). Data:
`results/strict-refactor.edn`.

## Test-driven, three roles (T2), long forms

Decided 2026-12-13 (see Decisions): the tests come from a separate spec writer, not from the coder.

- **Spec writer** (own context): instruction, current form, existing tests that mention the
  function. Returns a signature contract (arities, parameter types and allowed values, errors,
  return values), new tests that must fail on the current code, and replacements for existing
  tests whose old behavior the instruction deliberately changes. Never sees code attempts.
  Its reply is checked (sections present, clj-kondo, tests load, tests fail on current code),
  with up to 2 repair rounds.
- **Coder** (own context): instruction, contract, tests (read-only). Up to 3 repair rounds on
  clj-kondo errors, load errors, failing new tests, or new failures in the repo suite.
- **Dispute**: if the coder fails on tests, it may name one test form (deftest or helper) it
  believes is wrong. A fresh spec writer judges it without seeing the coder's code; its evidence
  is the instruction and the tests' output on the current code. KEEP, or a corrected form (which
  must again fail on the current code). Up to 2 disputes.
- Only green code is returned; otherwise T2 abstains.

Two runs of 48 (v1 had a feedback bug: suite failures that already existed in the baseline filled
the 1,500-character feedback and hid the new ones; v2 reports only new failures):

| run | returned | returned & strict pass | abstained | abstained but strict pass | strict overall | tokens | wall s |
| --- | -------- | ---------------------- | --------- | ------------------------- | -------------- | ------ | ------ |
| v1  | 13       | 13                     | 35        | 16                        | 29             | 4,745  | 31.7   |
| v2  | 12       | 12                     | 36        | 10                        | 22             | 4,839  | 32.4   |

For comparison, the direct edit A passes the strict judge 32/48, but nothing tells you which 32.

Where it stops (v2, abstain reasons): failing own tests 17, suite regressions 5, clj-kondo 8,
no valid spec 6.

- The spec writer's tests are the bottleneck: in 26 of 42 valid specs (v2; v1: 26 of 44), at
  least one new test fails on the reference solution, i.e. the test is wrong. Typical: bit
  arithmetic (uuid-06: version nibble read with a shift of 48 instead of 12, in a shared helper),
  identity comparisons (`(= (Object.) (Object.))`), invented methods (`.variantBit`).
- Disputes help but not enough: 25 disputes in v2; the judge changed 14 tests and kept 8; 5 of
  the changes measurably removed a wrong test. The coder at first deferred to wrong tests
  ("NO DISPUTE") until the dispute prompt asked it to check the assertion against the spec.
- Test updates work when the tests are found: cedn-20's spec writer updated
  `rank-boolean-test` and 3 other tests that encode the old order, then the coder passed on the
  first try (4/4 in v2). Discovery is by name only (tests mentioning `/<fn>`), so tests that
  reach the function through other functions (cedn-07: `emit` via `emit-str`) are not shown to
  the spec writer, and their deliberate changes end as suite regressions.
- clj-kondo as a gate catches real cross-platform bugs: all cedn-06 runs end on the ClojureScript
  `cond` error above; none of that code was returned.

### Conclusions

- Returning only tested code works as promised for precision: 25/25 returned edits pass the
  strict judge, with no cheats (no case where a changed test let wrong code through).
- The cost is coverage: T2 returns about 25% of the time, and about a third of its abstains
  threw away code that was actually correct. With this local model, writing correct tests is
  harder than writing the edit.
- Separate contexts did what they were meant to: the judge never saw the coder's code, and the
  coder could not touch tests. The failure mode is the opposite of cheating: everyone defers to
  the tests, including wrong ones.
- Next steps, if pursued: find affected tests by running the suite (route new suite failures to
  the spec writer, blind to code, to decide "deliberate change" or "regression"); review new
  tests against the contract before coding (a second spec-writer pass); give bit-level tests a
  property-style form (round-trip, compare with a reference computation) instead of hand-computed
  constants.
- Speed numbers are rough again: thermal heavy/throttled for 27 of 29 logged minutes
  (`results/thermal-t2.tsv`).

### Why the spec tests were wrong (T2 v2, 26 specs failing on the reference)

Replayed each failing spec's new tests on the reference solution (2026-12-14) and sorted the
first failure by cause:

| cause                                                   | specs | examples                                                                                                                                     |
| ------------------------------------------------------- | ----- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| wrong guess about existing code (setup, API, equality)  | 12    | uuid-04/07: fixture passes the wrong number of random bytes; cedn-08: expects returned data, code throws; cedn-14: `(= (Object.) (Object.))` |
| hand-computed expected value                            | 10    | cedn-10/11: ECMA number-format boundaries; cedn-09: epoch millis; uuid-06: version nibble                                                    |
| ambiguous instruction, other reading than the reference | 4     | cedn-06: ratio 7/1 as `"7.0"` (reference: `"7"`); cedn-07: where the reason goes in ex-data                                                  |

Bit operations, the case that motivated the discussion, appear in only 8 of the 42 valid specs
(7 of them wrong).

## Coder writes the tests (T3, T4), long forms

Run 2026-12-14 on 8124, 12 long-form tasks × 4 samples per variant (`results/runs-t34.edn`,
strict scores in `results/strict-t34.edn`). In both variants the spec writer first writes
acceptance criteria in prose and never sees code.

- **T4, contract first:** before any code, the coder proposes a signature and
  `[expression expected]` examples. The spec writer reviews them (with each example's result on
  the current code) and approves or asks for changes, up to 3 rounds. The harness turns the
  approved examples into tests the coder cannot change; implementation and disputes then work as
  in T2.
- **T3, review after:** the coder writes code and tests together until green, up to 4 rounds; the
  spec writer then reviews only the tests and their output on the current code, and approves or
  asks for changes.
- Not built yet: the mutation check on the coder's tests (T3), and extra coder tests on top of
  the contract (T4).

| variant | returned | false accepts | returned nothing, code was correct | strict overall | out tokens | wall s |
| ------- | -------- | ------------- | ---------------------------------- | -------------- | ---------- | ------ |
| A       | –        | –             | –                                  | 32             | 693        | 2.8    |
| T2      | 12       | 0             | 10                                 | 22             | 4,839      | 32.4   |
| T3      | 15       | 0             | 27                                 | 42             | 8,843      | 57.6   |
| T4      | 14       | 0             | 6                                  | 20             | 4,864      | 37.2   |

"Strict overall" counts the final code whether or not the variant returned it; "false accepts"
are returned edits that fail the strict judge.

- **No false accepts in any variant.** The separation question cannot be decided on this data:
  T2, T3 and T4 never returned wrong code (12, 15 and 14 returned edits).
- **T4 reviews were real, not rubber stamps:** 65 reviews, 26 approvals. Requests for changes
  named concrete errors: a wrong boundary value (cedn-10, `"1.0E21"`), a call to an arity that
  does not exist yet (uuid-07), an invalid Java call (uuid-06). Still, 10 of the 26 approved
  contracts fail on the reference solution. Those did not get through: the coder could not
  satisfy them (11 abstains at the edit step; 13 disputes, 3 changes).
- **T4 mostly stops before any code:** 21 of 48 abstain without an approved contract. About a
  third of those are format errors in the examples (unbalanced, not a pair, unresolved symbols),
  the rest are review rounds that ran out.
- **T3 writes the best code of all variants (42/48 strict), but its own tests throw most of it
  away:** 27 abstains had correct code. Causes: its tests fail on its own code (14), suite
  conflicts (6), and tests that do not parse or lint (9; long test sections with unbalanced
  parentheses, `#?` in a `.clj` test file, an invalid keyword). Writing criteria and tests
  alongside the code seems to improve the code itself (42 vs A's 32), though this is one run.
- **The spec writer approved 15 of 28 T3 test reviews**; 2 runs ended on a rejected review.
- Speed numbers are rough again: thermal heavy/throttled for 80 of 82 logged minutes
  (`results/thermal-t34.tsv`).

### Conclusions

- Keeping the spec writer away from code costs nothing in precision: every returned edit in T2,
  T3 and T4 was correct. The separation keeps everyone honest, as intended; this run had no
  cheating to catch, so it cannot show how much the separation itself contributes.
- The limit is coverage, and the cause is test-writing mechanics more than test logic: tests
  and examples that do not parse, call things that do not exist yet, or have wrong values.
  T3's 42/48 correct code against 15 returned shows how much is lost there.
- Most promising next step: keep T3's code path and repair its tests mechanically (clj-kondo
  repair rounds on the test section, as R2 does for refactors), and give T4 the same repair
  loop on the examples before they reach the spec writer.

### With syntax repair rounds (T3K, T4K)

Rerun 2026-12-14 on 8124 (`results/runs-t34k.edn`, `results/strict-t34k.edn`): same as T3 and
T4, plus up to 2 extra rounds that only fix syntax (clj-kondo errors, unparseable tests or
examples, load errors) and do not count against the logic rounds.

| variant | returned | false accepts | returned nothing, code was correct | strict overall | out tokens | wall s |
| ------- | -------- | ------------- | ---------------------------------- | -------------- | ---------- | ------ |
| T3      | 15       | 0             | 27                                 | 42             | 8,843      | 57.6   |
| T3K     | 19       | 0             | 26                                 | 45             | 11,327     | 77.8   |
| T4      | 14       | 0             | 6                                  | 20             | 4,864      | 37.2   |
| T4K     | 9        | 0             | 12                                 | 21             | 7,038      | 54.7   |

- **Still no false accepts**, now across 7 test-gated runs (T2 v1/v2, T3, T3K, T4, T4K).
- **T3K helps a little:** 19 returned instead of 15. Repair rounds were used in 36 of 48 runs,
  26 of them used both, and 8 runs still ended on tests that would not parse or lint. The test
  sections are long (often 80–180 lines), and long forms are where this model slips; two rounds
  of syntax fixes are not enough for them.
- **T4K is worse than T4:** 9 returned instead of 14. Repairs got more contracts to the spec
  writer, and it approved more wrong ones (15 of 28 approved contracts fail on the reference,
  against 10 of 26). The coder could not satisfy those, so they became abstains (16 at the edit
  step, against 11). Fixing syntax does not fix the values, and the review does not catch enough
  wrong values. With 48 runs per variant, part of the gap may be noise.
- Thermal heavy/throttled for all 112 logged minutes (`results/thermal-t34k.tsv`).

### Conclusions (repair rounds)

- Syntax repair recovers some of T3's correct code, but most of it is still thrown away: 26 of
  48 runs had correct code and returned nothing.
- What remains are wrong expected values and long, error-prone test sections, not syntax alone.
  Two directions follow from the data: ask for fewer, shorter tests (one deftest per criterion,
  checked and repaired one at a time, the way R1 edits one small form at a time), and show the
  spec writer what the coder's code actually returns for each example (observed behavior, still
  not the code itself), so wrong expected values stand out.

## Code first, behavior reviewed (T5, T5D, T5P), long forms

Run 2026-12-14 on 8124 (`results/runs-t5.edn`, `results/strict-t5.edn`), 12 long-form tasks × 4
samples per variant. All three:

1. The spec writer writes acceptance criteria.
2. The coder iterates its code until clj-kondo is clean and it loads (plus up to 2 syntax-only
   repair rounds).
3. The coder writes example calls per criterion, inputs only (at most 20).
4. The harness runs them on the old and the new code. The spec writer reviews the before/after
   table, plus any existing repo tests that now fail (deliberate change or regression?), without
   ever seeing the code. Approve, or send back with reasons, up to 3 review rounds.

Options on top of T5:

- **T5D, old vs new on generated inputs:** before any code exists, the spec writer writes a call
  function and 50–300 inputs. The review also lists every input whose result changed.
- **T5P, blind prediction:** before the reveal, the spec writer predicts each example's result;
  rows that differ from its prediction are marked in the review table.

| variant | returned | false accepts | returned nothing, code was correct | strict overall | reviews / approvals | out tokens | wall s |
| ------- | -------- | ------------- | ---------------------------------- | -------------- | ------------------- | ---------- | ------ |
| T3K     | 19       | 0             | 26                                 | 45             | –                   | 11,327     | 77.8   |
| T4K     | 9        | 0             | 12                                 | 21             | –                   | 7,038      | 54.7   |
| T5      | 25       | 0             | 13                                 | 38             | 72 / 25             | 4,117      | 29.9   |
| T5D     | 30       | 0             | 12                                 | 42             | 80 / 30             | 9,424      | 72.9   |
| T5P     | 18       | 1             | 22                                 | 39             | 104 / 18            | 5,656      | 45.9   |

"Correct" is the strict judge (hidden check, repo suite no worse than the reference, no new
clj-kondo errors).

- **T5 and T5D return the most of any test-gated variant,** with no false accepts: 25 and 30 of
  48, against 19 for T3K. T5 is also the cheapest test-gated variant (about 4k output tokens).
- **T5D is the best overall:** 30 returned, all correct, and 42 of 48 strict-correct. Its spec
  writer's input list passed validation (lint clean, runs on the old code, ≥ 20 inputs) in 30 of
  48 runs; those returned 21 of 30, the other 18 runs returned 9. So the old-vs-new list seems to
  help the review, but it was missing in over a third of the runs.
- **Most rejections were of correct code:** not-approved code was strict-correct in 11 of 13 (T5),
  12 of 13 (T5D) and 20 of 25 (T5P) runs. Many of those rejections were still fair on the
  evidence: the coder's examples often didn't show the behavior (a quoted form that evaluates to
  itself, `::invalid` that doesn't parse in the test namespace, `4/2` read as the integer 2).
- **T5P hurts:** fewer returned (18), more correct code rejected (22), and the only false accept
  of all test-gated runs. The predictions were poor: 1,206 of 1,813 predicted rows differed from
  the recorded result. Some of that is presentation (a predicted `#inst "..."` against a printed
  `#object[java.time.Instant ...]`, a predicted throw form against the actual message), but
  many predictions were plain wrong, e.g. on cedn-20 it predicted the old boolean order. The
  reviewer then distrusts correct results.
- **The false accept is the shared mistake Frank expected.** cedn-10 asks to lower the rule-1
  threshold from `n <= 21` to `n <= 15`. In this code `n` is the decimal exponent plus 1, so
  `1e15` has n = 16 and should become `"1e+15"`. The coder wrote `n <= 16`. The spec writer's own
  criteria misread `n` as the exponent, predicted `"1000000000000000"` for `1.0E15`, saw the code
  agree, and approved. Prediction turned a misunderstanding both sides share into agreement.
- **Existing tests that now fail were common:** about 30 of 48 runs in each variant had new suite
  failures to judge. For 8 of the 12 tasks the instruction deliberately changes tested behavior.
- Thermal heavy/throttled for 135 of 138 logged minutes (`results/thermal-t5.tsv`).
- A first T5 run was invalid: example results were read from clojure.test output, which the
  harness caps at 12,000 characters, so later rows showed a placeholder in 15 of 42 review tables.
  Fixed by writing results to a file; the old data is kept as `results/*-truncbug*` and not used.

### Conclusions (T5)

- Recording what the code does, instead of predicting it, is the right split: T5 and T5D return
  more correct code than any earlier test-gated variant and still return nothing wrong.
- The reviewer is now the bottleneck, and its main trouble is weak evidence, not cheating: bad
  example calls and missing old-vs-new lists. A syntax/eval repair round for examples that error
  or quote themselves, and a repair round for the spec writer's input list, are the cheap next
  steps.
- Don't ask the reviewer to predict first. Its predictions are worse than the code, so it
  rejects correct work, and when it shares the coder's misreading, the agreement looks like proof.

## Direct edit + clj-kondo loop (K), long forms

Two findings from 2026-12-14:

- **clj-kondo flags every wrong baseline edit.** In the strict-judge data for A (no new model
  calls), all 16 wrong edits have new clj-kondo errors and none of the 32 correct ones do:
  `cond requires even number of forms` (cedn-06), unresolved symbols (cedn-09), `Too many
  arguments to if.` (uuid-04), `Expected: number, received: string.` (uuid-06), wrong arity and
  an unmatched `(` (uuid-07).
- **K, run on 8124** (`results/runs-k.edn`, `results/strict-k.edn`): A's prompt, then up to 2
  rounds feeding back parse errors and new clj-kondo errors (latest attempt only, linted in the
  real file). Returned only when clean. No tests, no suite, no reviewer.

| variant | returned | false accepts | returned nothing, code was correct | strict overall | out tokens | wall s |
| ------- | -------- | ------------- | ---------------------------------- | -------------- | ---------- | ------ |
| A       | 48       | 16            | 0                                  | 32             | 693        | 2.8    |
| A + clj-kondo check | 32 | 0         | 0                                  | 32             | 693        | 2.8    |
| K       | 40       | 0             | 0                                  | 40             | 1,027      | 5.4    |
| T5D     | 30       | 0             | 12                                 | 42             | 9,424      | 72.9   |

- **Fair baseline (Frank, 2026-12-14):** best practice is to run clj-kondo after every edit anyway,
  so compare K with "A + clj-kondo check" (A's run, returning only edits that lint clean; no new
  run). The lint costs about 0.03 s per file and no tokens. The check alone removes all 16 wrong
  edits. Fixing the findings is what K adds: 33 of K's 48 runs were clean first try (674 tokens,
  3.5 s); the 15 with findings spent 743 tokens on the first attempt plus 1,060 on fixes (9.5 s).
  7 of those 15 were fixed and returned, 8 were still wrong after 2 rounds (cedn-06, uuid-06).
  The rest of the gap to "A + clj-kondo check" (40 against 32) is sampling noise in first
  attempts (33 clean against 32).
- **K returns more correct code than any other variant,** with no false accepts and no correct
  code held back, at about 1.5× A's tokens and a ninth of T5D's.
- 33 of 48 runs were clean first try, 6 needed one round, 9 used both. The repairs fixed uuid-04,
  uuid-07, cedn-09 and cedn-11 cases.
- The 8 abstains are all of cedn-06 (`cond` / ClojureScript) and all of uuid-06 (a string where a
  number is expected): the model repeats the same mistake in both rounds.
- T5D still writes slightly more correct code (42) and is the only variant that got uuid-06 right
  (4/4); K got 0/4 there.
- Caveat: this task set's failures happen to be the kind clj-kondo checks (arity, types,
  unresolved symbols). A logic error that type-checks would pass K. Thermal heavy/throttled during
  the run.

### Conclusions (K)

- The cheapest check is the strongest one here: a clj-kondo loop on the direct edit beats every
  test-gated variant on returned correct code, at almost no cost.
- A practical stack: K by default; escalate to T5D only when K abstains (cedn-06, uuid-06 here) or
  the change is one clj-kondo cannot judge.

## Second model: Inkling-2-Mini (A, K, T5D), long forms

Run 2026-12-14 on 8124 (`results/runs-ink.edn`, `results/strict-ink.edn`), same tasks, prompts
and harness, with `CLJDELIM_MODEL=Inkling-2-Mini-oQ4e-mtp`. Inkling's template has no
`enable_thinking`; "thinking off" is `reasoning_effort "none"`, and it still wrote about 1,200
characters of reasoning per answer in the pilot. T5D was stopped after 23 of 48 runs (cedn-02
to cedn-10 only) because each run took about 8.5 minutes.

| model / variant | returned | false accepts | returned nothing, code was correct | strict overall | out tokens | wall s |
| --------------- | -------- | ------------- | ---------------------------------- | -------------- | ---------- | ------ |
| Qwen4 A         | 48       | 16            | 0                                  | 32             | 693        | 2.8    |
| Qwen4 K         | 40       | 0             | 0                                  | 40             | 1,027      | 5.4    |
| Inkling A       | 48       | 21            | 0                                  | 27             | 1,696      | 21.9   |
| Inkling K       | 36       | 4             | 0                                  | 32             | 3,842      | 50.2   |
| Inkling T5D (23 runs) | 3  | 0             | 7                                  | 10             | 35,549     | 509    |

- **The clj-kondo trend holds:** clj-kondo flags 20 of Inkling A's 21 wrong edits, and K raises
  strict-correct code from 27 to 32.
- **But K is no longer airtight:** all 4 cedn-14 samples pass clj-kondo, parse and keep the suite
  green, yet fail the hidden check. A logic error that lints clean, the K caveat above, seen for
  the first time.
- **Inkling has real delimiter trouble:** 18 of its 48 A edits don't parse (Qwen4: 2), mostly
  extra closing parens at the end of long forms (cedn-08: 4 of 4). For this model the original
  question of this project (structural decoding, e.g. variant D) may matter after all.
- **T5D does not carry over:** the reviewer approved only 3 of 23 runs, 7 of the rejected had
  correct code, at about 35k tokens and 8.5 minutes per run.
- Thermal heavy/throttled for 266 of 267 logged minutes (`results/thermal-ink.tsv`).

## Agent harnesses: Swival and Claude Code on Qwen4, long forms

Run 2026-12-14 on 8124 (`scripts/agent.clj`, `results/runs-agent.edn`, `results/strict-agent.edn`):
12 long-form tasks × 2 samples (s0, s1) per agent, Qwen4 only.

- Each run gets a fresh scratch copy of the repo (`src`, `test`, `bb.edn`, `deps.edn`, clj-kondo
  config, `build.clj`, `bin/`; no `CLAUDE.md`, `.env` or docs) as a git repo, and the same prompt:
  file, function, instruction, "only change that function", tests run with `bb test:bb`.
- **Swival 1.9.9:** generic provider, thinking off, temperature 0 / 0.6, at most 14 turns, commands
  bb, clj-kondo, ls, git, grep, cat.
- **Claude Code 2.1.346:** `claude -p --bare`, a separate config folder, no telemetry, all model
  slots on Qwen4, at most 14 turns, file tools plus the same shell commands. No temperature flag
  (server default); it reported 0 thinking tokens.
- Scoring: the target form as the agent left it in the file, spliced into the original file and
  strict-judged like every other variant.

Harness variants restricted to the same samples (s0, s1) for comparison:

| setup        | runs | correct (strict) | wrong code left/returned | nothing returned | out tokens | in tokens | turns | wall s |
| ------------ | ---- | ---------------- | ------------------------ | ---------------- | ---------- | --------- | ----- | ------ |
| A            | 24   | 16               | 8                        | 0                | ~700       | ~700      | 1     | ~3     |
| K            | 24   | 20               | 0                        | 4                | ~1,000     | –         | 1–3   | ~5     |
| T5D          | 24   | 21 (13 returned) | 0                        | 11               | ~9,400     | –         | 5–10  | ~73    |
| Swival       | 24   | 22               | 2                        | 0                | 1,738      | 106,886   | 9.4   | 22.3   |
| Claude Code  | 24   | 21               | 1                        | 2                | 2,077      | 38,910    | 7.3   | 21.9   |

Agent input tokens are mostly prompt-cache hits (89 % cached in the Swival run I checked).

- **Both agents beat the scripted direct edit (A) clearly** and match or beat K and T5D on
  correct code, at about 20 s per edit. They read the surrounding code and ran the tests
  themselves: Swival ran `bb test:bb` in all 24 runs (clj-kondo in only 1; first count said 2).
- **Swival:** 22 of 24 correct. Both failures are cedn-06's ClojureScript `cond` bug, which passes
  the JVM tests and only clj-kondo catches; Swival didn't lint. 7 runs hit the 14-turn cap
  (exit 2), but the code was already right in all of them.
- **Claude Code:** 21 of 24 correct.
  - cedn-11 s1: it made the change, saw it break the repo's ECMA-262 reference tests, and
    **reverted it on purpose**, explaining why the instruction is wrong. The instruction
    deliberately changes tested behavior, so this counts as a failure here, but it is a defensible
    judgment.
  - cedn-14 s0: hit the turn cap with the file unchanged.
  - uuid-07 s0: called a helper `next-state*` it never defined (clj-kondo: unresolved symbol).
- **Other changes:** in uuid-06 both agents also touched code outside the target (and Swival left
  a stray `check_state.clj`); the judge only scores the target form.
- The 2 Swival and 1 Claude Code wrong edits would all have been caught by a final clj-kondo check,
  the same finding as K.
- A first agent run was invalid: the scratch copy lacked `build.clj` and `bin/`, so
  canonical-edn's version-test failed before any edit and Swival chased it. Fixed; the 3 records
  are kept as `results/runs-agent-missingfiles.edn`.
- Thermal heavy/throttled for 19 of 21 logged minutes (`results/thermal-agent.tsv`).

### Conclusions (agents)

- With the same model, a general agent that can read the repo and run the tests does as well as
  our best scripted variants, at agent cost (tens of thousands of mostly cached input tokens,
  ~20 s). The harness matters at least as much as the decoding tricks this project started with.
- What the agents lack is the one cheap check: neither lints by default. Adding "run clj-kondo on
  the file" to the agent's instructions (or as a hook) would likely have caught all 3 wrong edits.
- Scripted harnesses still win where control matters: fixed cost, no stray files, and a clear
  "returned / held back" signal instead of an agent's own judgment calls.

### With a clj-kondo instruction

Run 2026-12-15 on 8124 (`results/runs-agent-kondo.edn`, `results/strict-agent-kondo.edn`): the
same 12 tasks × 2 samples per agent, with one sentence added to the prompt: "Before you finish,
run `clj-kondo --lint <file>` and fix any errors it reports in your change."

| agent        | prompt | correct (strict) | wrong code left | nothing changed | out tokens | in tokens | turns | wall s |
| ------------ | ------ | ---------------- | --------------- | --------------- | ---------- | --------- | ----- | ------ |
| Swival       | plain  | 22               | 2               | 0               | 1,738      | 106,886   | 9.4   | 22.3   |
| Swival       | kondo  | 24               | 0               | 0               | 3,759      | 121,948   | 10.6  | 43.0   |
| Claude Code  | plain  | 21               | 1               | 2               | 2,077      | 38,910    | 7.3   | 21.9   |
| Claude Code  | kondo  | 24               | 0               | 0               | 2,214      | 45,112    | 8.3   | 24.5   |

- **Both agents get all 24 right**, the first setups in this project to do so on the long forms.
  Swival ran clj-kondo in all 24 runs (1 before), and both cedn-06 `cond` failures are gone.
- Claude Code's three plain-run failures are gone too, including the deliberate revert on cedn-11;
  with one run per sample that may be sampling luck rather than the instruction.
- **Cost:** small for Claude Code (+7 % output tokens, +12 % wall time). Swival doubled its output
  tokens and wall time; 8 of its 24 runs still hit the 14-turn cap (7 before), with the code
  already right. Claude Code hit the cap twice (cedn-09 s1, uuid-07 s1), also with correct code.
- Stray edits outside the target: 1 Swival (uuid-06 s1) and 2 Claude Code runs (2 and 2 before).
- Thermal heavy for 26 of 28 logged minutes (`results/thermal-agent-kondo.tsv`); wall times rough.

### With an enforced clj-kondo gate

Run 2026-12-15 on 8124 (`results/runs-agent-gate.edn`, `results/strict-agent-gate.edn`): the same
12 tasks × 2 samples, the **plain** prompt, and a gate that enforces the lint instead of asking for
it. `scripts/kondo-gate.clj` lints every changed Clojure file against the starting commit and, if
the change added clj-kondo errors, sends them back and asks for a fix, up to 3 rounds.

- **Swival:** its built-in `--reviewer` option runs the gate after each answer (exit 1 = retry
  with the gate's output as feedback; fresh turn budget per round).
- **Claude Code:** a real Stop hook can't be used in this setup. `--bare` skips hooks, both from
  `--settings` and from `--plugin-dir` (tested). Without `--bare` Claude Code sends its full
  system prompt (~57k tokens against ~4k), and in two cedn-06 pilots Qwen4 then wandered to the
  turn cap (317 s and 376 s, 27–32k output tokens; pilots kept as
  `results/runs-agent-gate-pilot-*.edn`). So the harness plays the Stop hook: after a normal
  finish it runs the same gate and, if it blocks, resumes the session with the errors (fresh turn
  budget per round, like Swival). In normal interactive use a Stop hook would do the same.
- As with a real Stop hook, a run that hits the turn cap never reaches the gate.

| agent        | prompt         | correct (strict) | wrong code left | nothing changed | out tokens | in tokens | turns | wall s |
| ------------ | -------------- | ---------------- | --------------- | --------------- | ---------- | --------- | ----- | ------ |
| Swival       | plain          | 22               | 2               | 0               | 1,738      | 106,886   | 9.4   | 22.3   |
| Swival       | kondo prompt   | 24               | 0               | 0               | 3,759      | 121,948   | 10.6  | 43.0   |
| Swival       | plain + gate   | 20               | 2               | 2               | 2,223      | 125,425   | 10.6  | 28.0   |
| Claude Code  | plain          | 21               | 1               | 2               | 2,077      | 38,910    | 7.3   | 21.9   |
| Claude Code  | kondo prompt   | 24               | 0               | 0               | 2,214      | 45,112    | 8.3   | 24.5   |
| Claude Code  | plain + gate   | 22               | 0               | 2               | 2,673      | 52,064    | 8.7   | 31.4   |

- **The gate caught every lint error it saw.** It blocked 3 runs, all on cedn-06's ClojureScript
  `cond` bug, and each was fixed in one round (Swival s0, Claude Code s0 and s1). Every other run
  passed the gate on the first check.
- **Swival's gap is the turn cap, not the gate.** 7 of its 24 runs hit the 14-turn cap (exit 2),
  so its reviewer never ran. One of them, cedn-06 s1, left the `cond` bug in. The other Swival
  failures aren't lint errors: cedn-10 s1 is a logic error that lints clean, and cedn-02 s1 (turn
  cap) and cedn-11 s0 ended without changing the target.
- **Claude Code's 2 failures are both cedn-11, reverted on purpose** after the change broke 110
  ECMA-262 reference tests, the same judgment call as in the plain run. A lint gate can't and
  shouldn't override that.
- **Prompt vs gate:** the prompt sentence did better here (24 and 24 against 20 and 22), but
  the gated run's failures are mostly not lint errors, so the difference is largely sampling
  across the turn cap and cedn-11, with 2 samples per task. The prompt also helps before the
  finish line: Swival lints during its turns, so the turn cap doesn't cut its check.
- **Practical path:** use both. The prompt sentence makes the agent lint as it works; the gate
  (Swival `--reviewer`, Claude Code Stop hook) guarantees nothing with new clj-kondo errors is
  accepted when the agent finishes. Raising Swival's turn cap, or gating on exit too, would close
  the turn-cap gap.
- Memory pressure was at warning for 5 of 24 logged minutes, with no swap traffic; thermal heavy
  for 22 of 24 (`results/thermal-agent-gate.tsv`).

### Swival with a history reset after a clean lint

Run 2026-12-15 on 8124 (`results/runs-agent-reset.edn`, `results/strict-agent-reset.edn`): Swival
with the kondo prompt plus `scripts/reset-filter.clj` as `--llm-filter`, 12 tasks × 2 samples.
Before each model request the filter finds the last step where clj-kondo came back clean and
replaces everything between the task and that step with one message: the target function as it is
now in the file, the changed files, "clj-kondo reports no errors", and the latest test result
(with "finish now" if no edit came after it). Frank's idea: once the repair is lint-clean, start
over from the repaired code and drop the history of the repair cycle.

| Swival setup         | correct (strict) | turn-cap exits | in tokens | of which uncached | out tokens | turns | file-read chars (all runs) | wall s |
| -------------------- | ---------------- | -------------- | --------- | ----------------- | ---------- | ----- | -------------------------- | ------ |
| kondo prompt         | 24               | 8              | 121,948   | 10,045            | 3,759      | 10.6  | 327,057                    | 43.0   |
| kondo prompt + reset | 24               | 16             | 152,853   | 21,825            | 3,419      | 12.0  | 612,131                    | 45.5   |

- **Same quality, higher cost.** Still 24 of 24 correct, but 25 % more input tokens, twice the
  uncached tokens, and twice as many runs ending at the 14-turn cap.
- **Resets fire often:** 23 of 24 runs reset, most of them 7–11 times, because Swival lints after
  nearly every step. Each reset dropped about 11k characters from the request.
- **The agent re-reads what the reset removed.** File-read output nearly doubled (327k → 612k
  characters; 85 reads against 63). With the old reads gone, the model reads the file again to get
  its bearings, so the context regrows and the saving is lost.
- **Each reset also breaks the prefix cache** from the cut point on, so the server re-processes the
  shortened history; that is the doubled uncached count.
- **Output tokens fell slightly** (3,419 against 3,759), and pure model time was a bit lower
  (32.7 s against 35.4 s), so the model didn't struggle with the summaries; it just took more turns.
- **Lessons:**
  - A reset only pays off if it happens once and the summary contains everything the agent
    still needs, so it doesn't go back for it. Resetting on every clean lint is too often.
  - The stale code in the history didn't hurt this model here (24 of 24 without the reset), so
    there was no quality gain left to win on these tasks.
  - Better places for a reset: once per run, when the agent moves from editing to verifying, and
    with the surrounding code it read (not only the target function) in the summary. Or let the
    agent decide, with Swival's own `snapshot` tool.
- Thermal heavy for 18 of 19 logged minutes, memory normal (`results/thermal-agent-reset.tsv`).

#### Version 2: one reset per edit cycle, firm hint, richer summary

Run 2026-12-15 on 8124 (`scripts/reset-filter2.clj`, `results/runs-agent-reset2.edn`,
`results/strict-agent-reset2.edn`), same setup otherwise. Changes from version 1:

- **One reset per edit cycle:** the cut is the first clean lint after an edit and only moves after
  the next edit-and-clean-lint (14 runs had 1 cut, 9 had 2, 1 none).
- **Frozen summary:** written once when the cut appears and reused word for word, so the
  shortened history stays identical and the prefix cache works after the reset.
- **Frank's firm hint:** "This is the current, clj-kondo-clean version … It is the only version
  that matters: earlier versions no longer exist, so don't reconstruct, re-read or compare with
  them."
- **More context:** signatures and first docstring lines of the same-file functions the target
  calls, the tests that mention it, and either "the rest of the file and all other files are
  unchanged" or a diff of changes outside the target.

| Swival setup          | correct (strict) | turn-cap exits | in tokens | of which uncached | out tokens | turns | source reads (chars) | test reads (chars) | wall s |
| --------------------- | ---------------- | -------------- | --------- | ----------------- | ---------- | ----- | -------------------- | ------------------ | ------ |
| kondo prompt          | 24               | 8              | 121,948   | 10,045            | 3,759      | 10.6  | 44 (275,985)         | 19 (51,072)        | 43.0   |
| + reset v1            | 24               | 16             | 152,853   | 21,825            | 3,419      | 12.0  | 51 (493,409)         | 34 (118,722)       | 45.5   |
| + reset v2            | 22               | 20             | 164,468   | 19,663            | 4,142      | 13.4  | 54 (498,793)         | 31 (98,698)        | 52.2   |

- **Worse, not better.** 22 of 24 correct, 20 of 24 runs at the 14-turn cap, and 35 % more input
  tokens than without a reset.
  - cedn-11 s0: Swival reported the change done and the tests green, but its final code fails the
    hidden check.
  - uuid-06 s1: hit the turn cap without changing the target.
- **Fewer cuts didn't stop the re-reading.** Source reads stayed at v1's level, and test reads
  only dropped a little.
- **Why, in one example (cedn-20 s0):** the reset came at turn 5, right after the first clean
  lint. Then the tests failed, because the instruction changes behavior that `rank-boolean-test`
  asserts. The agent spent turns 6–14 reading and grepping that test file to work out why,
  then edited the test. This investigation is the work itself, not a reaction to the reset.
  The listed test names may also have pointed it at the test files.
- **Lessons:**
  - On these tasks the first clean lint comes early (turn ~4), and the expensive part comes after
    it: finding out why tests fail. A reset at that point drops exactly the context the agent is
    about to need, and no summary of the target function replaces it.
  - The stale versions of the code weren't what cost tokens. Re-reads are driven by what the
    agent still has to find out, and here that's the tests.
  - A reset would fit better after the tests pass and before a long final phase, which these short
    tasks don't have. On longer, multi-step agent sessions it may still pay off.
- Thermal heavy for 19 of 21 logged minutes, memory normal (`results/thermal-agent-reset2.tsv`).

## Limits

- 31 tasks × 4 samples is small: differences of ±6 in 124 are within noise. Raw counts above.
- Two repos only (uuidv7, canonical-edn); signet was not used.
- The failures shared by every variant (uuid-03/04/06/07) are semantic errors on hard tasks,
  not delimiter problems.
- Thinking off only. The handoff's optional thinking-on rerun of the best two variants was
  not done.
- MTP only; DFlash2 was not tested (decision of 2026-12-13).

## Open questions (handoff §9)

- Does Qwen4 merge delimiters as much as Qwen3? Yes: 4,275 merged tokens against 5,339
  (`results/phase1.md`).
- DFlash2 with grammar and the patched tokenizer: not tested (MTP only). MTP stayed active on
  every variant.
- Does the model degrade with split tokenization? Yes, strongly (see H1). In the smoke tests C
  also looped in thinking mode (`results/phase2.md`).
- Does the prefix cache report cached tokens for the system prompt? Yes: 350–510 of 440–540
  prompt tokens per request were cached.

## Open questions for Frank

- Push to the remote? The handoff counts pushing as part of done.
- Stop the experiment server on 8125 (frees ~46 GB; 8124 reloads Qwen4 on its next request)?
- Run the optional thinking-on rerun of A and D (~250 requests, longer per request)?
  → All resolved, see Decisions.
- Variant T (test-driven): when the code cannot go green, should the model be allowed to revise
  tests: (a) never, abstain; (b) its own new tests only; (c) its own tests and existing repo
  tests that the instruction deliberately changes? Pilot: correct code was rejected once for
  each reason (cedn-20: existing `rank-boolean-test` encodes the old order; uuid-06: the model's
  own test had a masking bug and fails on the reference too).
  → Resolved, see Decisions (separate spec writer, T2).
- T2 next step: route new suite failures to the spec writer (blind to code) to decide
  "deliberate change" or "regression", so affected tests are found by running the suite rather
  than by name? Worth a run (~200–300 requests on 8124)?
- T3 (Frank's proposal, 2026-12-14): spec writer gives prose acceptance criteria only; the coder
  writes tests and code together; a blind judge reviews the tests (plus their observed
  inputs → outputs) against the criteria, never the code. Add a mutation check on the coder's
  tests and measure false accepts against the hidden checks? ~150–250 requests on 8124.
- T4 (Frank's second option, 2026-12-14): contract first. Spec writer gives acceptance criteria;
  before any code, the coder proposes the interface plus example inputs → expected outputs as
  EDN; the spec writer approves or sends it back; the harness turns the approved examples into
  tests the coder cannot change; the coder then adds its own tests and writes the code. A
  contract value that later proves wrong needs the spec writer's re-approval. Run T3 and T4
  side by side (~300–450 requests on 8124)?
  → Run 2026-12-14, see "Coder writes the tests (T3, T4)" and Decisions.
- T3/T4 next step: add clj-kondo repair rounds for the coder's tests (T3) and contract examples
  (T4), so syntax slips stop discarding correct code? ~100–200 requests on 8124.
  → Run 2026-12-14, see "With syntax repair rounds (T3K, T4K)".
- T5 (Frank's proposal, 2026-12-14): code first, tests after. Spec writer gives criteria; the
  coder iterates to working code (clj-kondo + repo suite); then it writes example calls for each
  criterion and the harness records what the code actually returns; the spec writer reviews that
  input → output table against the criteria (never the code) and sends it back with reasons, or
  approves. Measures the reviewer alone, since the tests no longer catch anything by themselves.
  ~150–250 requests on 8124?
  → Run 2026-12-14. As built: the coder's loop checks clj-kondo and loading only; existing
  repo tests that fail after the change go to the reviewer, who decides "deliberate change" or
  "regression". See "Code first, behavior reviewed (T5, T5D, T5P)".
- T5 next step: add repair rounds for example calls that error or don't show the behavior, and
  for the spec writer's T5D input list (valid in only 30 of 48 runs), then rerun T5D? ~150
  requests on 8124.
- Agent harness comparison (Frank, 2026-12-14): run the same long-form tasks through Swival and
  Claude Code (`claude -p` with `ANTHROPIC_BASE_URL` at 8124), both on Qwen4, in scratch repo
  copies, judged by the strict judge? 12 tasks × 2 samples per agent; after the Inkling runs.
  → Run 2026-12-14, see "Agent harnesses: Swival and Claude Code on Qwen4".
- Agents next step: rerun both agents with one added instruction ("run clj-kondo on the file
  before you finish"), to see if it removes their remaining wrong edits? 48 runs on 8124.
  → Run 2026-12-15, see "With a clj-kondo instruction": 24 of 24 for both agents.
- Enforced gate instead of the prompt (Frank, 2026-12-15): Swival `--reviewer` and a Claude Code
  Stop hook running clj-kondo. → Run 2026-12-15, see "With an enforced clj-kondo gate".
- Combined prompt + gate, with a higher Swival turn cap (or gating on turn-cap exits too)? Would
  confirm the practical setup; 48 runs on 8124.
- History reset after a clean lint (Frank, 2026-12-15). → Run 2026-12-15, see "Swival with a
  history reset after a clean lint": same 24/24, but 25 % more input tokens. A one-time reset with
  a richer summary would be the next variant, if worth it.
  → Version 2 run 2026-12-15 (one reset per edit cycle, Frank's firm hint, richer summary): 22/24,
  35 % more input tokens; see "Version 2" under that section.
- Options not tried yet (2026-12-14), for tests that check conformance to the requirements
  before, during or after coding. Which are worth a run?
  - **Properties instead of values:** the spec writer states requirements as properties
    (round-trip, ordering, invariants, "default equals explicit 7"), checked with test.check on
    generated inputs. Avoids hand-computed values, the second-biggest cause of wrong tests.
  - **Old vs new on generated inputs:** for behavior the instruction does not change, compare the
    old and new code on many generated inputs. Mechanical, nobody writes expected values.
  - **Blind prediction before the reveal:** the reviewer predicts the results for the example
    inputs first, then sees the recorded ones; disagreements get a closer look. Counters rubber
    stamping in T5.
  - **Several implementations vote:** run 3–4 independent code samples on the same examples;
    inputs where they disagree go to the reviewer.
  - **Back-translation:** a separate model describes in prose what the new code does; the spec
    writer compares that description with the criteria, still without seeing code.
  - **Thinking on for the spec writer and reviewer:** all runs so far had thinking off; working
    out expected values is where reasoning should help most.
  - **Mutation check on the coder's tests** (T3, proposed earlier, not built).
  - **Keep approved T5 tables as regression tests:** once approved, the recorded results become
    tests for the next change.

## Decisions

- 2026-12-13: Pushed. Stopped the 8125 experiment server; 8124 reloads Qwen4 on its next request.
- 2026-12-13: No thinking-on rerun: the thinking-off data already answers H1–H3.
- 2026-12-13: Test revisions go through a separate spec writer (T2): it writes the contract and
  tests and updates deliberately changed tests up front; the coder can only dispute, and a fresh
  spec writer judges disputes without seeing the coder's code.
- 2026-12-14: Built and ran T3 and T4 (Frank: spec writer gives criteria, coder writes tests,
  spec writer judges tests rather than code). No false accepts in either; coverage stays near 30%.
- 2026-12-14: Added syntax-only repair rounds (T3K, T4K): T3K 19 returned (T3 15), T4K 9 (T4 14);
  still no false accepts.
- 2026-12-14: Built and ran T5 (code first, recorded behavior reviewed) with options 2 (T5D, old vs
  new on spec-writer inputs) and 3 (T5P, blind prediction). T5D best: 30 returned, 0 false
  accepts; T5P worse and had the only false accept.
- 2026-12-14: Built and ran K (direct edit + clj-kondo loop): 40 returned, 0 false accepts, best
  value of all variants. Next: the same setups (A, K, T5D) on Inkling-2-Mini, to see if the trend
  holds for another model.
- 2026-12-14: Inkling-2-Mini A/K/T5D run; T5D stopped after 23 runs (Frank) to start the agent
  comparison. clj-kondo trend holds; Inkling adds delimiter errors and K's first false accepts.
- 2026-12-14: Ran Swival and Claude Code on Qwen4 (Frank): 22 and 21 of 24 correct, against 16 for
  A and 20 for K on the same samples.
- 2026-12-15: Reran both agents with "run clj-kondo before you finish" (Frank): 24 of 24 correct
  for both, against 22 and 21 without it; the instruction is the cheapest fix found so far.
- 2026-12-15: Enforced clj-kondo gate on both agents (Frank): it fixed every lint error it saw;
  failures left are turn-cap exits that skip the gate, one logic error, and cedn-11 reverts.
- 2026-12-15: Swival history reset after each clean lint (Frank's idea, run for learning): 24 of 24,
  but the agent re-read the dropped files and used 25 % more input tokens; not worth it as built.
- 2026-12-15: Reset filter v2 (one reset per edit cycle, firm hint, richer summary): 22 of 24, 35 %
  more input tokens; the agent needs the dropped context to chase test failures. No further reset runs planned.
