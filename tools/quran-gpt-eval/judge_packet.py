#!/usr/bin/env python3
"""Turns an eval result into blind grading packets: per question, the answers of all variants under
shuffled letters (the key mapping letters to variants is written separately).

Usage: python3 -I judge_packet.py results/<run>.json --parts 2
"""
import argparse
import json
import pathlib
import random

HERE = pathlib.Path(__file__).resolve().parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("result")
    ap.add_argument("--parts", type=int, default=2)
    args = ap.parse_args()
    results = json.loads(pathlib.Path(args.result).read_text(encoding="utf-8"))
    questions = {q["id"]: q for q in json.loads((HERE / "questions.json").read_text(encoding="utf-8"))}
    rng = random.Random(4242)
    by_q = {}
    for r in results:
        by_q.setdefault(r["question"], []).append(r)
    key, packets = {}, [[] for _ in range(args.parts)]
    for i, (qid, answers) in enumerate(by_q.items()):
        rng.shuffle(answers)
        letters = {}
        block = [f"## {qid}", f"Question ({questions[qid]['lang']}): {questions[qid]['q']}",
                 f"What a good answer needs: {questions[qid]['check']}", ""]
        for n, a in enumerate(answers):
            letter = chr(ord("A") + n)
            letters[letter] = a["variant"]
            text = a.get("guarded_text") or a.get("text") or f"(no answer: {a.get('error') or a.get('incomplete') or 'empty'})"
            block += [f"### Answer {letter}", text.strip(), ""]
        key[qid] = letters
        packets[i % args.parts].append("\n".join(block))
    out = pathlib.Path(args.result).with_suffix("")
    for p, blocks in enumerate(packets):
        path = pathlib.Path(f"{out}.judge{p + 1}.md")
        path.write_text("\n\n".join(blocks), encoding="utf-8")
        print("wrote", path)
    pathlib.Path(f"{out}.key.json").write_text(json.dumps(key, indent=1), encoding="utf-8")
    print("wrote", f"{out}.key.json")


if __name__ == "__main__":
    main()
