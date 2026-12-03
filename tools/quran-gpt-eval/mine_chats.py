#!/usr/bin/env python3
"""Finds chats in the Firestore export (export_chats.py) where users were unhappy with QuranGPT's
answer, as material for the eval. Real user content: everything stays in results/ (gitignored).

Stage 1 (here, no API calls): rebuild each conversation and score every answer by what the user
did next and by red flags in the answer itself:
- the next message complains or corrects ("falsch", "wrong", "yanlış", "خطأ", "salah", ...),
- the user asks the same thing again (the answer did not satisfy),
- the user names a different verse reference than the answer cited,
- the user insists ("I asked", "answer the question", "?"),
- the answer says it could not find the verse, mentions files/knowledge base, or was cut off.
Stage 2 (classify_chats.py) lets a model confirm the candidates and name the problem.

Usage: python3 -I mine_chats.py [--chats results/chats.jsonl] [--out results/candidates.jsonl]
"""
import argparse
import collections
import datetime
import json
import pathlib
import re

HERE = pathlib.Path(__file__).resolve().parent
FOLLOW_UP_MINUTES = 15

# complaints and corrections in the app's main languages (lower-cased, matched as substrings or words)
COMPLAINT = re.compile("|".join([
    # en
    r"\bwrong\b", r"\bincorrect\b", r"not (?:true|correct|right)", r"\bfalse\b", r"you(?:'re| are) wrong",
    r"\bmistake\b", r"doesn'?t exist", r"does not exist", r"not in the quran", r"\bliar\b", r"\blie\b",
    r"that'?s not", r"\bnonsense\b", r"made (?:that|it) up", r"not what i asked", r"\bfake\b",
    # de
    r"\bfalsch", r"stimmt nicht", r"nicht richtig", r"\bquatsch\b", r"\bunsinn\b", r"das ist nicht",
    r"gibt es nicht", r"\blüge", r"erfunden", r"nicht korrekt", r"\bfehler\b",
    # tr
    r"yanlış", r"yanlis", r"\bhata", r"doğru değil", r"dogru degil", r"öyle değil", r"yalan",
    # id / ms
    r"\bsalah\b", r"tidak benar", r"\bkeliru\b", r"bukan begitu", r"\bbohong\b", r"tidak betul",
    # ar / ur / fa
    r"خطأ", r"خطا", r"غلط", r"ليس صحيح", r"غير صحيح", r"كذب", r"ليست صحيحة", r"اشتباه", r"نادرست", r"جھوٹ",
    # fr / es / it / pt / nl
    r"\bfaux\b", r"\berreur\b", r"pas vrai", r"\bincorrecto\b", r"\bfalso\b", r"no es (?:cierto|verdad|correcto)",
    r"\bsbagliat", r"non è vero", r"\berrado\b", r"não é verdade", r"\bfout\b", r"klopt niet",
    # ru / bn / hi
    r"неправильно", r"неверно", r"ошибк", r"неправда", r"ভুল", r"गलत",
]), re.I)
INSIST = re.compile("|".join([
    r"i asked", r"answer (?:the|my) question", r"you didn'?t answer", r"read again", r"try again",
    r"ich (?:habe|hab) (?:dich )?gefragt", r"beantworte", r"das war nicht die frage", r"nochmal",
    r"soruma cevap", r"cevap ver", r"jawab pertanyaan", r"أجب", r"اجب عن", r"سألتك",
    r"^\?+$", r"^what\?*$", r"^was\?*$", r"^\.\.\.$",
]), re.I)
ANSWER_FLAGS = {
    "not_found": re.compile(r"could not find this specific verse|konnte diesen vers nicht finden|"
                            r"don'?t have reliable information|keine verlässlichen informationen", re.I),
    "mentions_files": re.compile(r"uploaded files?|your (?:files|documents)|the documents you|"
                                 r"knowledge base|wissensbasis|【", re.I),
}
REF = re.compile(r"(?<![\d:])(\d{1,3})\s?:\s?(\d{1,3})(?![\d:])")


def parse_time(t):
    try:
        return datetime.datetime.fromisoformat(str(t).replace("Z", "+00:00"))
    except ValueError:
        return None


def trigrams(text):
    t = re.sub(r"\s+", " ", (text or "").lower()).strip()
    return {t[i:i + 3] for i in range(max(0, len(t) - 2))}


def similarity(a, b):
    x, y = trigrams(a), trigrams(b)
    return len(x & y) / len(x | y) if x and y else 0.0


def is_assistant(m):
    return (m.get("sender") or "").lower() in ("assistant", "quran gpt", "qurangpt")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--chats", default=str(HERE / "results" / "chats.jsonl"))
    ap.add_argument("--out", default=str(HERE / "results" / "candidates.jsonl"))
    args = ap.parse_args()

    by_user = collections.defaultdict(list)
    senders = collections.Counter()
    for line in open(args.chats, encoding="utf-8"):
        m = json.loads(line)
        if not m.get("text"):
            continue
        m["t"] = parse_time(m.get("createdAt"))
        if m["t"] is None:
            continue
        senders[m.get("sender")] += 1
        by_user[m["user"]].append(m)
    print("senders:", senders.most_common(5))

    stats = collections.Counter()
    candidates = []
    for user, msgs in by_user.items():
        msgs.sort(key=lambda m: m["t"])
        for i, a in enumerate(msgs):
            if not is_assistant(a) or i == 0 or is_assistant(msgs[i - 1]):
                continue
            q = msgs[i - 1]
            stats["answers"] += 1
            nxt = msgs[i + 1] if i + 1 < len(msgs) and not is_assistant(msgs[i + 1]) else None
            if nxt and (nxt["t"] - a["t"]).total_seconds() > FOLLOW_UP_MINUTES * 60:
                nxt = None
            signals = []
            if nxt:
                stats["with_follow_up"] += 1
                f = nxt["text"].strip()
                if COMPLAINT.search(f):
                    signals.append("complaint")
                if INSIST.search(f):
                    signals.append("insist")
                if similarity(f, q["text"]) > 0.6:
                    signals.append("asked_again")
                cited = {m.groups() for m in REF.finditer(a["text"])}
                named = {m.groups() for m in REF.finditer(f)}
                # "(Context: (2:3)) …" is the app's verse menu asking about the next verse, not a correction
                if cited and named and not (named & cited) and not f.startswith("(Context:"):
                    signals.append("other_reference")
            for name, rx in ANSWER_FLAGS.items():
                if rx.search(a["text"]):
                    signals.append(name)
            if a["text"].rstrip()[-1:].isalnum() and len(a["text"]) > 600:
                signals.append("cut_off")
            if not signals:
                continue
            for s in signals:
                stats[s] += 1
            history = [{"role": "assistant" if is_assistant(m) else "user", "text": m["text"]}
                       for m in msgs[max(0, i - 7):i - 1]]
            candidates.append({"user": user, "time": a["t"].isoformat(), "signals": signals,
                               "history": history, "question": q["text"], "answer": a["text"],
                               "follow_up": nxt["text"] if nxt else None})
    with open(args.out, "w", encoding="utf-8") as out:
        for c in candidates:
            out.write(json.dumps(c, ensure_ascii=False) + "\n")
    print("users:", len(by_user), dict(stats))
    print("wrote", args.out, len(candidates))


if __name__ == "__main__":
    main()
