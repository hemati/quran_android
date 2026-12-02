#!/usr/bin/env python3
"""Compare OpenAI models for QuranGPT with the app's own system prompt, vector store and limits.

Usage:
  OPENAI_KEY_FILE=~/.config/rattil/openai-key python3 -I eval.py \
      --variant "today:model=gpt-4.1-mini" \
      --variant "luna-v2:model=gpt-6-luna,effort=none,store=vs_…,max=8,filter=1" [--only fatiha_de]

Variant options: model, effort (reasoning models), store (vector store, default: the app's),
max (file_search max_num_results), filter=1 (search only the question's language, KB v2).
The key is read from $OPENAI_API_KEY or the file in $OPENAI_KEY_FILE and is never printed.
"""
import argparse
import json
import subprocess
import os
import pathlib
import re
import sys
import time
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
BACKEND = ROOT / "firebase/functions"


def app_config():
    """The prompt, vector store and output limits the backend (firebase/functions) uses."""
    prompt_js = (BACKEND / "prompt.js").read_text(encoding="utf-8")
    prompt = json.loads(prompt_js[prompt_js.index("module.exports = ") + len("module.exports = "):].rstrip().rstrip(";"))
    vector_store = re.search(r'QURANGPT_VECTOR_STORE_ID \|\| "(vs_[^"]+)"', (BACKEND / "index.js").read_text()).group(1)
    chat_js = (BACKEND / "chat.js").read_text()
    max_out = int(re.search(r"DEFAULT_MAX_OUTPUT_TOKENS = (\d+)", chat_js).group(1))
    max_out_reasoning = int(re.search(r"DEFAULT_MAX_OUTPUT_TOKENS_REASONING = (\d+)", chat_js).group(1))
    return prompt, vector_store, max_out, max_out_reasoning


def api_key():
    key = os.environ.get("OPENAI_API_KEY", "").strip()
    if not key and os.environ.get("OPENAI_KEY_FILE"):
        key = pathlib.Path(os.path.expanduser(os.environ["OPENAI_KEY_FILE"])).read_text().strip()
    if not key:
        sys.exit("no key: set OPENAI_API_KEY or OPENAI_KEY_FILE")
    return key


KB_LANGS = {"ar", "en", "de", "tr", "id", "ms", "ur", "fa", "fr", "es", "ru", "bn", "hi", "zh", "ja", "ko",
            "it", "nl", "pl", "pt", "sv"}


def ask(key, model, effort, prompt, vector_store, question, max_out, max_results=0, lang=None, note=None):
    tool = {"type": "file_search", "vector_store_ids": [vector_store]}
    if max_results:
        tool["max_num_results"] = max_results
    if lang:
        tool["filters"] = {"type": "eq", "key": "lang", "value": lang if lang in KB_LANGS else "en"}
    body = {
        "model": model,
        "instructions": prompt,
        "input": (question if isinstance(question, list) else [{"role": "user", "content": question}])
                 + ([{"role": "developer", "content": note}] if note else []),
        "max_output_tokens": max_out,
        "tools": [tool],
    }
    if effort:
        body["reasoning"] = {"effort": effort}
    for attempt in range(6):
        req = urllib.request.Request(
            "https://api.openai.com/v1/responses",
            data=json.dumps(body).encode(),
            headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"},
        )
        start = time.time()
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                data = json.load(resp)
            break
        except urllib.error.HTTPError as e:
            detail = e.read().decode(errors="replace")
            if e.code == 429 and attempt < 5:
                wait = re.search(r"try again in ([0-9.]+)(ms|s)", detail)
                time.sleep((float(wait.group(1)) / (1000 if wait.group(2) == "ms" else 1) + 1) if wait else 10)
                continue
            return {"error": f"HTTP {e.code}: {detail[:300]}", "seconds": time.time() - start}
    seconds = time.time() - start
    text, searches = "", 0
    for item in data.get("output", []):
        if item.get("type") == "file_search_call":
            searches += 1
        if item.get("type") == "message":
            for c in item.get("content", []):
                if c.get("type") == "output_text":
                    text += c.get("text", "")
    usage = data.get("usage", {})
    return {
        "text": text,
        "status": data.get("status"),
        "incomplete": (data.get("incomplete_details") or {}).get("reason"),
        "seconds": round(seconds, 1),
        "input_tokens": usage.get("input_tokens", 0),
        "cached_tokens": (usage.get("input_tokens_details") or {}).get("cached_tokens", 0),
        "output_tokens": usage.get("output_tokens", 0),
        "reasoning_tokens": (usage.get("output_tokens_details") or {}).get("reasoning_tokens", 0),
        "file_searches": searches,
    }


PRICES = {  # $ per 1M tokens: input, cached input, output (developers.openai.com/api/docs/pricing, 2026-12-02)
    "gpt-4.1-mini": (0.40, 0.10, 1.60),
    "gpt-6-luna": (0.10, 0.01, 0.50),
    "gpt-5.6-luna": (0.20, 0.02, 1.20),
    "gpt-6.1-terra": (1.00, 0.05, 5.00),
    "gpt-6.2-sol": (2.00, 0.20, 10.00),     # cached = 0.1x input (prompt-caching guide), unverified per model
    "gpt-6.2-astra": (8.00, 0.80, 40.00),
}
FILE_SEARCH_CALL = 0.0025


def guard(text, lang):
    out = subprocess.run(["node", str(BACKEND / "guard-cli.js")], input=json.dumps(
        {"text": text, "lang": lang if lang in KB_LANGS else "en"}) + "\n",
        capture_output=True, text=True, timeout=60)
    return json.loads(out.stdout)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", action="append", required=True,
                    help="label:model=ID,effort=none,store=vs_…,max=8,filter=1")
    ap.add_argument("--only", action="append", default=[], help="question id(s)")
    ap.add_argument("--conversations", action="store_true",
                    help="run the multi-turn conversations in conversations.json instead of the questions")
    args = ap.parse_args()

    prompt, default_store, max_out, max_out_reasoning = app_config()
    key = api_key()
    questions = json.loads((HERE / ("conversations.json" if args.conversations else "questions.json"))
                           .read_text(encoding="utf-8"))
    if args.conversations:
        # each user turn becomes one entry; the history holds the model's own earlier answers as the
        # user saw them (after the verse guard), like the app sends them
        questions = [dict(c, id=f"{c['id']}#{i + 1}", q=turn, conv=c["id"], turn=i + 1)
                     for c in questions for i, turn in enumerate(c["turns"])]
    if args.only:
        questions = [q for q in questions if q["id"] in args.only]

    results = []
    for spec in args.variant:
        label, _, rest = spec.partition(":")
        opts = dict(kv.split("=", 1) for kv in rest.split(",") if kv)
        model, effort = opts["model"], opts.get("effort", "")
        store, max_results = opts.get("store", default_store), int(opts.get("max", "0"))
        use_filter = opts.get("filter") == "1"
        limit = max_out_reasoning if effort else max_out
        history = {}
        for q in questions:
            if "conv" in q:
                msgs = history.setdefault(q["conv"], [])
                msgs.append({"role": "user", "content": q["q"]})
                q = dict(q, q=list(msgs[-7:]))
            r = ask(key, model, effort, prompt, store, q["q"], limit, max_results, q["lang"] if use_filter else None)
            r.update({"variant": label, "model": model, "effort": effort, "question": q["id"]})
            if r.get("text"):
                # what the user would see: the backend's verse guard checks every quote and reference,
                # and asks once more when the answer cites a verse that does not exist
                checked = guard(r["text"], q["lang"])
                if checked.get("note"):
                    retry = ask(key, model, effort, prompt, store, q["q"], limit, max_results,
                                q["lang"] if use_filter else None, note=checked["note"])
                    if retry.get("text"):
                        r["first_text"], r["retried"] = r["text"], True
                        for k in ("text", "input_tokens", "cached_tokens", "output_tokens", "reasoning_tokens"):
                            r[k] = retry[k] if k == "text" else r[k] + retry[k]
                        r["file_searches"] += retry["file_searches"]
                        checked = guard(r["text"], q["lang"])
                r["guarded_text"], r["verse_fixes"] = checked["text"], checked["fixes"]
                r["invalid_after"] = checked.get("invalid", [])
            if "conv" in q:
                r.update({"conv": q["conv"], "turn": q["turn"], "user": q["q"][-1]["content"]})
                history[q["conv"]].append({"role": "assistant", "content": r.get("guarded_text") or r.get("text") or ""})
            if model in PRICES and "error" not in r:
                pi, pc, po = PRICES[model]
                fresh = r["input_tokens"] - r["cached_tokens"]
                r["usd"] = round((fresh * pi + r["cached_tokens"] * pc + r["output_tokens"] * po) / 1e6
                                 + r["file_searches"] * FILE_SEARCH_CALL, 6)
            results.append(r)
            print(f"{label:14} {q['id']:20} {r.get('seconds', 0):5}s in={r.get('input_tokens', '-')} "
                  f"out={r.get('output_tokens', '-')} reason={r.get('reasoning_tokens', '-')} "
                  f"fs={r.get('file_searches', '-')} usd={r.get('usd', '-')} fixes={[f['type'] for f in r.get('verse_fixes', [])]} "
                  f"{r.get('error', r.get('incomplete') or '')}",
                  flush=True)

    out_dir = HERE / "results"
    out_dir.mkdir(exist_ok=True)
    labels = "-".join(v.partition(":")[0] for v in args.variant)
    out = out_dir / f"{time.strftime('%Y%m%d-%H%M%S')}{'-conv' if args.conversations else ''}-{labels}.json"
    out.write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding="utf-8")
    print("wrote", out)
    by = {}
    for r in results:
        if "usd" in r:
            by.setdefault(r["variant"], []).append(r)
    for label, rs in by.items():
        n = len(rs)
        print(f"SUMMARY {label:14} answers={n} avg_usd={sum(r['usd'] for r in rs) / n:.5f} "
              f"avg_in={sum(r['input_tokens'] for r in rs) // n} avg_s={sum(r['seconds'] for r in rs) / n:.1f}")


if __name__ == "__main__":
    main()
