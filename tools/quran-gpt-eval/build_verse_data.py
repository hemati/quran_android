#!/usr/bin/env python3
"""Writes firebase/functions/quran/<lang>.json ({"2:255": "text", ...}) from quran_kb/, so the backend
can check every verse the model cites against the real text (verses.js)."""
import json
import pathlib
import re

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
    if lang == "ar":
        # Tanzil's text puts the Basmala before verse 1 of every surah but 1 and 9; it is not part of
        # that verse, and a quote of 105:1 must not get it
        basmala = verses["1:1"]
        for s in range(2, 115):
            if s != 9 and verses[f"{s}:1"].startswith(basmala):
                verses[f"{s}:1"] = verses[f"{s}:1"][len(basmala):].strip()
    data = {"source": name, "attribution": [a for a in attribution if a], "verses": verses}
    (OUT / f"{lang}.json").write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    print(f"{lang}.json {len(verses)} verses")

# The Arabic text in simple (imla'i) spelling, for checking Arabic quotes: models write يا أيها and الصلاة,
# the Uthmani text has يٰٓأيها and الصلوٰة. Tanzil's quran-simple, as shipped in TeX Live's quran package
# (texlive-lang-arabic), one verse per line in order.
SIMPLE = pathlib.Path("/usr/share/texlive/texmf-dist/tex/latex/quran/qurantext-simple.def")
order = list(json.loads((OUT / "ar.json").read_text(encoding="utf-8"))["verses"])
texts = [re.sub(r"^\\basmalah\s*", "", m.group(1)).strip() for m in re.finditer(r"^\\qt@newcmd\\qurantext@[ivxlcdm]+\{(.*?)\\qt@no\{", SIMPLE.read_text(encoding="utf-8"), re.M)]
assert len(texts) == 6236, len(texts)
data = {"source": "tanzil quran-simple (TeX Live quran package)", "attribution": ["Tanzil Quran Text, tanzil.net"],
        "verses": dict(zip(order, texts))}
(OUT / "ar-simple.json").write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
print("ar-simple.json", len(texts), "verses")
