#!/usr/bin/env python3
"""Writes firebase/functions/quran/<lang>.json ({"2:255": "text", ...}) from quran_kb/, so the backend
can check every verse the model cites against the real text (verses.js)."""
import json
import pathlib

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OUT = ROOT / "firebase/functions/quran"
FILES = ["ar.quran", "en.sahih", "de.bubenheim", "tr.diyanet", "id.indonesian", "ms.basmeih", "ur.maududi",
         "fa.makarem", "fr.hamidullah", "es.cortes", "ru.kuliev", "bn.bengali", "hi.hindi", "zh.majian",
         "ja.japanese", "ko.korean", "it.piccardo", "nl.leemhuis", "pl.bielawskiego", "pt.elhayek", "sv.bernstrom"]

OUT.mkdir(parents=True, exist_ok=True)
for name in FILES:
    lang = name.split(".")[0]
    verses, last, attribution = {}, None, []
    for raw in (ROOT / "quran_kb" / f"{name}.txt").read_text(encoding="utf-8").splitlines():
        if raw.startswith("#"):
            attribution.append(raw.lstrip("# ").rstrip())
            continue
        if not raw.strip():
            continue
        parts = raw.split("|", 2)
        if len(parts) != 3:
            if last:
                verses[last] += " " + raw.strip()
            continue
        last = f"{int(parts[0])}:{int(parts[1])}"
        verses[last] = parts[2].strip()
    assert len(verses) == 6236, (name, len(verses))
    data = {"source": name, "attribution": [a for a in attribution if a], "verses": verses}
    (OUT / f"{lang}.json").write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    print(f"{lang}.json {len(verses)} verses")
