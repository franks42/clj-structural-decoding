# Grammar speed for variant D (2026-12-13)

`scripts/grammar_bench.py`: xgrammar 0.2.9 (oMLX dev venv), Qwen4 vocab (248,320), per-token
`fill_next_token_bitmask` time while walking the 932-token A answer to task cedn-10.

| grammar                                                    | mask mean | note                                   |
| ---------------------------------------------------------- | --------- | -------------------------------------- |
| `clojure-form-full.ebnf` (full syntax sketch from handoff) | 251 ms    | pilot: 249 s for 932 tokens on server  |
| same + end-of-token lookaheads (no ambiguity)              | 251 ms    | ambiguity was not the cause            |
| balance-only, one char per step (`plain ::= [^…]`)         | 46 ms     |                                        |
| balance-only, plain runs as one char-class star (current)  | 0.6 ms    | `scripts/clojure-form.ebnf`            |
| reference: built-in JSON grammar / free text               | ~0 ms     |                                        |

Reading: on this vocab, any recursive grammar makes the thousands of delimiter-bearing tokens
(`)))`, `(def`, …) context-dependent, so each step re-checks them; per-character alternations
multiply that. Writing plain text as `[^…]*` runs lets xgrammar handle it as one state.

The current D grammar enforces exactly one balanced top-level collection (list/vector/map) with
strings, char literals and comments handled; it does not check Clojure token syntax. That is
enough for H3 (does constrained decoding eliminate unbalanced output).
