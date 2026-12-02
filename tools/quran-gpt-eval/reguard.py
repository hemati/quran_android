#!/usr/bin/env python3
"""Runs the backend's current verse guard again over saved raw answers (no API calls) and lists every
change it makes, to check the guard itself.

Usage: python3 -I reguard.py results/r2-merged.json results/*-conv-*.json
"""
import json
import pathlib
import subprocess
import sys

HERE = pathlib.Path(__file__).resolve().parent
GUARD = HERE.parents[1] / "firebase/functions/guard-cli.js"


def main(paths):
    qs = {q["id"]: q for q in json.loads((HERE / "questions.json").read_text(encoding="utf-8"))}
    cv = {c["id"]: c for c in json.loads((HERE / "conversations.json").read_text(encoding="utf-8"))}
    for path in paths:
        results = json.loads(pathlib.Path(path).read_text(encoding="utf-8"))
        rows = [r for r in results if r.get("text")]
        inp = "".join(json.dumps({"text": r["text"], "lang": (cv[r["conv"]] if "conv" in r else qs[r["question"]])["lang"]})
                      + "\n" for r in rows)
        out = subprocess.run(["node", str(GUARD)], input=inp, capture_output=True, text=True, check=True).stdout.splitlines()
        for r, line in zip(rows, out):
            g = json.loads(line)
            r["guarded_text"], r["verse_fixes"], r["invalid_after"] = g["text"], g["fixes"], g.get("invalid", [])
            real = [f"{f['type']}:{f['ref']}" + (f"->{f['actual']}" if "actual" in f else "")
                    for f in g["fixes"] if f["type"] != "artifact"]
            if real:
                print(f"{r['variant']:12} {r['question']:22} {real}")
        pathlib.Path(path).write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main(sys.argv[1:])
