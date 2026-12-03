#!/usr/bin/env python3
"""Stage 2 of finding unhappy chats: a cheap model reads each candidate from mine_chats.py (question,
answer, the user's next message) and says whether the user was unhappy and why. Real user content
stays in results/ (gitignored).

Usage: OPENAI_KEY_FILE=~/.config/rattil/openai-key-luma python3 -I classify_chats.py [--limit 4000]
"""
import argparse
import concurrent.futures as cf
import json
import time
import pathlib
import urllib.error
import urllib.request

import importlib.util

# eval.py from this folder (python -I leaves the script's folder off sys.path)
_spec = importlib.util.spec_from_file_location("ev", pathlib.Path(__file__).resolve().parent / "eval.py")
ev = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ev)

HERE = pathlib.Path(__file__).resolve().parent
REASONS = ["wrong_quran_quote", "wrong_reference", "wrong_fact", "invented_hadith", "did_not_answer",
           "refused_or_not_found", "wrong_language", "too_long_or_cut_off", "off_topic_request", "other"]
INSTRUCTIONS = (
    "You review one exchange from QuranGPT, a chatbot in a Quran app. Given the user's question, the bot's "
    "answer and (if any) the user's next message, decide whether the user was unhappy with the answer or "
    "the answer failed them. Signs: the user says it is wrong, corrects a verse or fact, repeats the "
    "question, says the bot did not answer, or the bot refused / said it could not find a verse that exists. "
    "A user merely asking a new, unrelated question is not unhappy. Reply with JSON only: "
    '{"unhappy": true|false, "reason": one of ' + json.dumps(REASONS) + ', "lang": ISO 639-1 code of the '
    'user\'s question, "note": one short English sentence on what went wrong (no personal details)}')


def classify(key, c):
    body = {"model": "gpt-6-luna", "reasoning": {"effort": "none"}, "instructions": INSTRUCTIONS,
            "max_output_tokens": 200, "text": {"format": {"type": "json_object"}},
            # json_object output needs the word "json" in the input itself
            "input": "Exchange (json): " + json.dumps({"question": c["question"][:2000], "answer": c["answer"][:3000],
                                 "next_user_message": (c["follow_up"] or "")[:1000]}, ensure_ascii=False)}
    req = urllib.request.Request("https://api.openai.com/v1/responses", data=json.dumps(body).encode(),
                                 headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                data = json.load(r)
            text = "".join(x.get("text", "") for o in data.get("output", []) if o.get("type") == "message"
                           for x in o.get("content", []))
            return json.loads(text)
        except (urllib.error.URLError, json.JSONDecodeError, TimeoutError) as e:
            if attempt == 3:
                detail = e.read().decode(errors="replace")[:200] if hasattr(e, "read") else str(e)[:200]
                return {"error": detail}
            time.sleep(5 * (attempt + 1) if getattr(e, "code", None) == 429 else 1)
    return {"error": True}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--candidates", default=str(HERE / "results" / "candidates.jsonl"))
    ap.add_argument("--out", default=str(HERE / "results" / "classified.jsonl"))
    ap.add_argument("--limit", type=int, default=4000, help="newest candidates to classify")
    args = ap.parse_args()
    key = ev.api_key()
    cands = [json.loads(l) for l in open(args.candidates, encoding="utf-8")]
    # what the user did next is the strongest sign; answer-only flags (cut off, "knowledge base") after
    strong = {"complaint", "insist", "asked_again", "other_reference"}
    cands.sort(key=lambda c: c["time"], reverse=True)
    cands.sort(key=lambda c: not strong & set(c["signals"]))  # stable: strong first, each part newest first
    cands = cands[:args.limit]
    with cf.ThreadPoolExecutor(16) as pool, open(args.out, "w", encoding="utf-8") as out:
        for n, (c, verdict) in enumerate(zip(cands, pool.map(lambda c: classify(key, c), cands)), 1):
            out.write(json.dumps({**c, "verdict": verdict}, ensure_ascii=False) + "\n")
            if n % 250 == 0:
                print(n, "classified", flush=True)
    print("wrote", args.out, len(cands))


if __name__ == "__main__":
    main()
