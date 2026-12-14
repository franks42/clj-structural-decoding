# scripts/grammar_bench.py — per-token xgrammar mask time for a grammar on the Qwen4 vocab.
# usage: <omlx dev venv python> -I grammar_bench.py <grammar.ebnf> <text-file>
import sys, time
from omlx._torch_stub import install; install()
import numpy as np, xgrammar as xgr
from transformers import AutoTokenizer
tok = AutoTokenizer.from_pretrained(sys.argv[3] if len(sys.argv) > 3 else
      __import__("os").path.expanduser("~/.omlx/models/mlx-community/Qwen4-35B-A3B-oQ6e-mtp"), trust_remote_code=True)
info, _ = tok.init_xgrammar()
t = time.time(); cg = xgr.GrammarCompiler(info).compile_grammar(open(sys.argv[1]).read()); print(f"compile {time.time()-t:.2f}s")
text = open(sys.argv[2]).read()
ids = tok.encode(text, allow_special_tokens=False)
m = xgr.GrammarMatcher(cg)
bm = np.full((1, (info.vocab_size + 31) // 32), -1, dtype=np.int32)  # as omlx/api/grammar.py
times = []
for i in ids:
    t = time.time(); m.fill_next_token_bitmask(bm); times.append(time.time() - t)
    assert m.accept_token(i), f"rejected token {tok.decode([i])!r}"
print(f"tokens {len(ids)} | mask mean {1000*np.mean(times):.1f} ms | p90 {1000*np.percentile(times,90):.1f} ms | max {1000*max(times):.1f} ms | terminated-ok {m.is_terminated() or m.accept_token(info.stop_token_ids[0])}")
