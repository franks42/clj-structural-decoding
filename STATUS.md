---
updated: 2026-12-22
---

# STATUS: where the experiment stands (resume here)

Read this first after a restart. `HANDOFF.md` is the original design (2026-12-13);
`results/report.md` has every result, the open questions and the decisions.

## State at the 2026-12-22 reboot

- Git: `main` clean and pushed (`origin/main` = last commit). Nothing unpushed.
- Running jobs: none. No harness, agent, logger or experiment server was running.
- oMLX dev server on `127.0.0.1:8124` (`~/Development/omlx`, `fix-5969` build, settings
  `~/.omlx-dev`) was serving `Qwen4-35B-A3B-oQ6e-mtp`. After the reboot it is likely down;
  Frank starts it (Rex tab "omlx 8124"). Don't start or reconfigure it without asking.
- Experiment server on 8125 (`scripts/exp-server.sh`, PR #6108 build in
  `~/Development/omlx-909f3e61`, settings `~/.omlx-exp`) is stopped since 2026-12-13.
  Its cloned models (`~/.omlx-exp/models/*-cljdelim*`) are kept; only needed for variants C/C0/C1.
- Nothing pending: the last request (reset filter v2) is done, written up and pushed.
  Don't start new runs or push without Frank asking.

## What was learned (one line each; details in results/report.md)

- H1 (one token per delimiter): rejected; split tokenizer hurts badly (C/C1 ~5% pass).
- H2 (one-line input): fewer tokens, worse on long forms; good once forms are small (R1).
- H3 (grammar): no unbalanced output, but Qwen4 almost never unbalances anyway.
- Long forms are where edits fail. clj-kondo in the loop is the big, cheap win:
  - scripted K (direct edit + clj-kondo repair): 40/48 correct, 0 wrong returned;
  - agents (Swival, Claude Code on Qwen4) with "run clj-kondo before you finish": 24/24 each.
- Test-driven variants (T2–T5): never returned wrong code, but held back much correct code and
  cost 10×+ tokens; T5D best of them (30/48 returned, 0 wrong).
- Enforced gate (Swival `--reviewer`, emulated Claude Stop hook): fixes every lint error it sees;
  Swival turn-cap exits skip it. Practical path: prompt sentence + gate.
- History reset after a clean lint (Swival `--llm-filter`, v1 and v2): costs 25–35 % more input
  tokens; the agent re-reads what was dropped. No further reset runs planned.
- Inkling-2-Mini: clj-kondo trend holds; it also makes real delimiter errors.

## Open items (await Frank; listed under "Open questions for Frank" in the report)

- Combined prompt + gate with a higher Swival turn cap (or gating turn-cap exits), 48 runs.
- T5 next step: repair rounds for example calls and the T5D input list, then rerun T5D.
- Untried options list (properties/test.check, voting, back-translation, thinking on, ...).

## How to run things

- Before heavy requests: `llm-mon status --json`; after: `llm-mon events -n 10`.
- Scripted harness (Babashka): `bb scripts/run.clj run --port 8124 --variants K --tasks ... --out results/<file>.edn`;
  strict judge: `bb scripts/run.clj strict --in results/runs-X.edn --out results/strict-X.edn`;
  tables: `bb scripts/report.clj`. Header of `scripts/run.clj` lists all commands.
- Agents: `bb scripts/agent.clj go --agents swival,claude --samples 1 --out results/runs-agent-X.edn
  [--prompt kondo] [--gate true] [--reset true|v2]`, then
  `bb scripts/agent.clj judge --in results/runs-agent-X.edn --out results/strict-agent-X.edn`.
  Runs resume: records already in the out file are skipped.
  - Scratch repos live in `$TMPDIR/cljdelim-agent/` (temporary, safe to lose).
  - Claude Code runs with `--bare` (hooks don't fire there), so the harness emulates the Stop hook.
  - Gate: `scripts/kondo-gate.clj`; reset filters: `scripts/reset-filter.clj`, `reset-filter2.clj`.
- Tasks: `tasks/uuidv7.edn`, `tasks/cedn.edn` (repos `~/Development/uuidv7.cljc`,
  `~/Development/canonical-edn`); 12 long-form tasks used for most later runs.
- Python only for tokenizer scripts, in `.venv` (gitignored; recreate with tiktoken, regex,
  transformers if needed).

## Things to leave alone

- Original model folder `~/.omlx/models/mlx-community/Qwen4-35B-A3B-oQ6e-mtp` and `~/.omlx`
  config: never modify.
- The Swival clone `~/Development/swival` (read only). Any Swival session not started by me.
- `swival-b909/` is a gitignored local copy of an earlier Swival test (contains a `.env`).
- The bb-llm-monitor: only read it, never stop it.
