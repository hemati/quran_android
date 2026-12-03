#!/usr/bin/env python3
"""Replays real chats where users were unhappy (classify_chats.py) through the current backend setup
(model, prompt, knowledge base, verse guard with retry) and writes blind grading packets: per case the
conversation, the user's reaction to the old answer, and old and new answer under shuffled letters.
Real user content stays in results/ (gitignored).

Usage: OPENAI_KEY_FILE=~/.config/rattil/openai-key-luma python3 -I replay_chats.py --per-reason 10 --parts 3
"""
import argparse
import collections
import concurrent.futures as cf
import json
import pathlib
import random

import importlib.util

# eval.py from this folder (python -I leaves the script's folder off sys.path)
_spec = importlib.util.spec_from_file_location("ev", pathlib.Path(__file__).resolve().parent / "eval.py")
ev = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ev)

HERE = pathlib.Path(__file__).resolve().parent
FOCUS = ["wrong_quran_quote", "wrong_reference", "wrong_fact", "invented_hadith", "refused_or_not_found",
         "did_not_answer", "wrong_language", "too_long_or_cut_off", "other"]


def replay(key, prompt, store, limit, case):
    lang = case["verdict"].get("lang") or "en"
    lang = lang if lang in ev.KB_LANGS else "en"
    msgs = [{"role": m["role"], "content": m["text"]} for m in case["history"][-6:]]
    msgs.append({"role": "user", "content": case["question"]})
    r = ev.ask(key, "gpt-6.1-terra", "none", prompt, store, msgs, limit, 8, lang)
    if not r.get("text"):
        return {"new": None, "error": r.get("error") or r.get("incomplete")}
    checked = ev.guard(r["text"], lang)
    if checked.get("note"):
        retry = ev.ask(key, "gpt-6.1-terra", "none", prompt, store, msgs, limit, 8, lang, note=checked["note"])
        if retry.get("text"):
            checked = ev.guard(retry["text"], lang)
    return {"new": checked["text"], "fixes": [f["type"] for f in checked["fixes"]], "lang": lang}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--classified", default=str(HERE / "results" / "classified.jsonl"))
    ap.add_argument("--per-reason", type=int, default=10)
    ap.add_argument("--parts", type=int, default=3)
    ap.add_argument("--out", default=str(HERE / "results" / "replay"))
    args = ap.parse_args()
    rng = random.Random(4711)
    rows = [json.loads(l) for l in open(args.classified, encoding="utf-8")]
    unhappy = [r for r in rows if r["verdict"].get("unhappy") and r["verdict"].get("reason") in FOCUS]
    by_reason = collections.defaultdict(list)
    for r in unhappy:
        by_reason[r["verdict"]["reason"]].append(r)
    picked = []
    for reason in FOCUS:
        group = by_reason[reason]
        rng.shuffle(group)
        picked += group[:args.per_reason]
    print("unhappy:", len(unhappy), {k: len(v) for k, v in by_reason.items()}, "picked:", len(picked))

    prompt, store, _, limit = ev.app_config()
    key = ev.api_key()
    with cf.ThreadPoolExecutor(4) as pool:
        results = list(pool.map(lambda c: replay(key, prompt, store, limit, c), picked))
    cases = [{**c, **r, "id": f"case{n + 1:03d}"} for n, (c, r) in enumerate(zip(picked, results))]
    pathlib.Path(args.out + ".json").write_text(json.dumps(cases, ensure_ascii=False, indent=1), encoding="utf-8")

    key_map, packets = {}, [[] for _ in range(args.parts)]
    for n, c in enumerate(cases):
        answers = [("old", c["answer"]), ("new", c["new"] or "(no answer)")]
        rng.shuffle(answers)
        key_map[c["id"]] = {chr(65 + i): name for i, (name, _) in enumerate(answers)}
        hist = "\n".join(f"- {m['role']}: {m['text'][:600]}" for m in c["history"][-4:]) or "(none)"
        block = [f"## {c['id']}", f"Earlier conversation (shortened):\n{hist}", "",
                 f"User question: {c['question']}", "",
                 f"How the user reacted to the answer the app gave back then: {c['follow_up'] or '(no reply)'}", ""]
        for i, (_, text) in enumerate(answers):
            block += [f"### Answer {chr(65 + i)}", text.strip(), ""]
        packets[n % args.parts].append("\n".join(block))
    for p, blocks in enumerate(packets):
        pathlib.Path(f"{args.out}.judge{p + 1}.md").write_text("\n\n".join(blocks), encoding="utf-8")
    pathlib.Path(args.out + ".key.json").write_text(json.dumps(key_map, indent=1), encoding="utf-8")
    print("wrote", args.out + ".json", "and", args.parts, "packets")


if __name__ == "__main__":
    main()
