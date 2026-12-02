#!/usr/bin/env python3
"""Turns conversation runs (eval.py --conversations) into blind grading packets: per conversation,
each system's whole conversation under a shuffled letter (the key is written separately).

Usage: python3 -I conv_packet.py results/<run1>.json results/<run2>.json … --parts 3 --out results/conv
"""
import argparse
import json
import pathlib
import random

HERE = pathlib.Path(__file__).resolve().parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("results", nargs="+")
    ap.add_argument("--parts", type=int, default=3)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    convs = {c["id"]: c for c in json.loads((HERE / "conversations.json").read_text(encoding="utf-8"))}
    runs = {}
    for path in args.results:
        for r in json.loads(pathlib.Path(path).read_text(encoding="utf-8")):
            runs.setdefault(r["conv"], {}).setdefault(r["variant"], []).append(r)
    rng = random.Random(4243)
    key, packets = {}, [[] for _ in range(args.parts)]
    for i, (cid, by_variant) in enumerate(runs.items()):
        variants = sorted(by_variant)
        rng.shuffle(variants)
        block = [f"## {cid}", f"Language of the app: {convs[cid]['lang']}",
                 f"What good answers need: {convs[cid]['needs']}", ""]
        key[cid] = {}
        for n, v in enumerate(variants):
            letter = chr(ord("A") + n)
            key[cid][letter] = v
            block.append(f"### Conversation {letter}")
            for t in sorted(by_variant[v], key=lambda r: r["turn"]):
                text = t.get("guarded_text") or t.get("text") or f"(no answer: {t.get('error') or t.get('incomplete') or 'empty'})"
                block += [f"**User (turn {t['turn']}):** {t['user']}", "", f"**Assistant (turn {t['turn']}):**",
                          text.strip(), ""]
        packets[i % args.parts].append("\n".join(block))
    for p, blocks in enumerate(packets):
        path = pathlib.Path(f"{args.out}.judge{p + 1}.md")
        path.write_text("\n\n".join(blocks), encoding="utf-8")
        print("wrote", path, path.stat().st_size // 1024, "KB")
    pathlib.Path(f"{args.out}.key.json").write_text(json.dumps(key, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main()
