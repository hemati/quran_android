#!/usr/bin/env python3
"""Exports the chats the app stored in Firestore (users/{installId}/messages) to a local JSONL file
in results/ (gitignored: real user content, never commit it). Uses the gcloud login (Admin access).

Usage: python3 -I export_chats.py [--out results/chats.jsonl]
"""
import argparse
import json
import pathlib
import subprocess
import time
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
URL = "https://firestore.googleapis.com/v1/projects/quran-82a42/databases/(default)/documents:runQuery"


def token():
    return subprocess.run(["gcloud", "auth", "print-access-token"], capture_output=True, text=True).stdout.strip()


def value(v):
    return next(iter(v.values())) if v else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(HERE / "results" / "chats.jsonl"))
    args = ap.parse_args()
    out = open(args.out, "w", encoding="utf-8")
    tok, tok_time, cursor, total = token(), time.time(), None, 0
    while True:
        if time.time() - tok_time > 1800:
            tok, tok_time = token(), time.time()
        query = {"from": [{"collectionId": "messages", "allDescendants": True}],
                 "orderBy": [{"field": {"fieldPath": "__name__"}, "direction": "ASCENDING"}], "limit": 5000}
        if cursor:
            query["startAt"] = {"values": [{"referenceValue": cursor}], "before": False}
        req = urllib.request.Request(URL, data=json.dumps({"structuredQuery": query}).encode(), headers={
            "Authorization": "Bearer " + tok, "x-goog-user-project": "quran-82a42", "Content-Type": "application/json"})
        for attempt in range(5):
            try:
                with urllib.request.urlopen(req, timeout=300) as r:
                    rows = json.load(r)
                break
            except Exception as e:  # transient errors: retry
                if attempt == 4:
                    raise
                time.sleep(5 * (attempt + 1))
        docs = [r["document"] for r in rows if "document" in r]
        if not docs:
            break
        for d in docs:
            f = d.get("fields", {})
            parts = d["name"].split("/documents/")[1].split("/")
            out.write(json.dumps({"user": parts[1], "doc": parts[3], "text": value(f.get("text")),
                                  "createdAt": value(f.get("createdAt")), "sender": value(f.get("sender"))},
                                 ensure_ascii=False) + "\n")
        total += len(docs)
        cursor = docs[-1]["name"]
        print(f"{total} messages", flush=True)
    out.close()
    print("wrote", args.out, total)


if __name__ == "__main__":
    main()
