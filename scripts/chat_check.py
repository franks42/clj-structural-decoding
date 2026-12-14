# scripts/chat_check.py — one chat request to the experiment server; prints content, reasoning, usage, timing.
# usage: python chat_check.py <model> <think:on|off> [extra-json]
import json, sys, time, urllib.request
model, think = sys.argv[1], sys.argv[2] == "on"
body = {"model": model, "max_tokens": 1500, "temperature": 0,
        "chat_template_kwargs": {"enable_thinking": think},
        "messages": [{"role": "system", "content": "You edit Clojure. Output exactly one top-level Clojure form, no prose, no code fences."},
                     {"role": "user", "content": "(defn area [{:keys [w h]}] (* w h))\n\nInstruction: return nil when w or h is nil."}]}
if len(sys.argv) > 3: body.update(json.loads(sys.argv[3]))
req = urllib.request.Request("http://127.0.0.1:8125/v1/chat/completions", json.dumps(body).encode(),
                             {"content-type": "application/json"})
t = time.time(); r = json.load(urllib.request.urlopen(req, timeout=600)); dt = time.time() - t
m = r["choices"][0]["message"]
print(f"[{model} think={think}] {dt:.1f}s usage={r.get('usage')}")
print("reasoning:", repr((m.get("reasoning_content") or m.get("reasoning") or "")[:300]))
print("content:", repr(m.get("content")))
