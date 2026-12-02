#!/usr/bin/env python3
"""Builds the QuranGPT knowledge base v2 and uploads it as a new OpenAI vector store.

v1 (vs_69601adb…) holds the plain Tanzil files ("2|255|text"): no sura names, all 21 languages in
one search, 800-token chunks. A question like "What does Al-Fatiha mean?" found no Fatiha verses
at all, and every answer carried ~15k tokens of unrelated passages.

v2: every verse line carries its reference and sura name ("[1:1 Al-Fatihah] …"), every sura starts
with a header with its names (transliterated, English meaning, Arabic, local), chunks are smaller,
and each file has a `lang` attribute so the backend can search only the user's language.

Usage:
  python3 -I build_kb.py --out kb_v2                 # build the files only
  OPENAI_KEY_FILE=… python3 -I build_kb.py --out kb_v2 --upload
"""
import argparse
import json
import os
import pathlib
import re
import sys
import time
import unicodedata
import urllib.request
import xml.etree.ElementTree as ET

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SOURCES = ROOT / "quran_kb"
NAMES = ROOT / "common/ui/core/src/main/res"

# the 21 files of v1 (the extra Albanian variants and the duplicate Uthmani text stay out)
FILES = [
    "ar.quran", "en.sahih", "de.bubenheim", "tr.diyanet", "id.indonesian", "ms.basmeih", "ur.maududi",
    "fa.makarem", "fr.hamidullah", "es.cortes", "ru.kuliev", "bn.bengali", "hi.hindi", "zh.majian",
    "ja.japanese", "ko.korean", "it.piccardo", "nl.leemhuis", "pl.bielawskiego", "pt.elhayek",
    "sv.bernstrom",
]
# Android resource folder per language, where it differs from the file prefix
RES_LANG = {"id": "in"}


def string_array(path, name):
    if not path.exists():
        return None
    root = ET.parse(path).getroot()
    for arr in root.iter("string-array"):
        if arr.get("name") == name:
            return [(item.text or "").strip() for item in arr.iter("item")]
    return None


def ascii_name(name):
    """'Al-Fātiḥah' -> 'Al-Fatihah', so plain-typed queries match too."""
    folded = unicodedata.normalize("NFKD", name)
    return "".join(c for c in folded if not unicodedata.combining(c)).replace("ʿ", "").replace("ʾ", "").replace("'", "")


def sura_names():
    base = NAMES / "values/sura_names.xml"
    translit = string_array(base, "sura_names")
    meaning = string_array(base, "sura_names_translation")
    arabic = [re.sub(r"[ً-ٰٟۖ-ۭ]", "", n) for n in string_array(NAMES / "values-ar/sura_names.xml", "sura_names")]
    assert len(translit) == len(meaning) == len(arabic) == 114
    return translit, meaning, arabic


def build(out_dir):
    translit, meaning, arabic = sura_names()
    out_dir.mkdir(parents=True, exist_ok=True)
    built = []
    for name in FILES:
        lang = name.split(".")[0]
        local = string_array(NAMES / f"values-{RES_LANG.get(lang, lang)}/sura_names.xml", "sura_names")
        header, lines, current = [], [], None
        for raw in (SOURCES / f"{name}.txt").read_text(encoding="utf-8").splitlines():
            if raw.startswith("#") or not raw.strip():
                if raw.startswith("#"):
                    header.append(raw)  # Tanzil license and attribution stay with the text
                continue
            parts = raw.split("|", 2)
            if len(parts) != 3:
                # a stray line break inside a verse: it belongs to the previous verse
                if lines:
                    lines[-1] += " " + raw.strip()
                continue
            sura, aya, text = parts
            s = int(sura)
            plain = ascii_name(translit[s - 1])
            if s != current:
                current = s
                names = [f"Surah {s}", translit[s - 1], plain, meaning[s - 1], arabic[s - 1]]
                if local and local[s - 1] not in names:
                    names.append(local[s - 1])
                lines.append("")
                lines.append("## " + " · ".join(dict.fromkeys(names)))
            lines.append(f"[{s}:{aya} {plain}] {text}")
        path = out_dir / f"{name}.txt"
        path.write_text("\n".join(lines).strip() + "\n\n" + "\n".join(header) + "\n", encoding="utf-8")
        built.append((path, lang))
        print(f"{path.name:24} {path.stat().st_size:>9} bytes, lang={lang}")
    return built


def api(key, method, path, body=None, files=None):
    url = "https://api.openai.com/v1" + path
    headers = {"Authorization": "Bearer " + key}
    if files:
        boundary = "----rattil" + str(int(time.time() * 1000))
        parts = []
        for k, v in (body or {}).items():
            parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode())
        fname, data = files
        parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{fname}"\r\n'
                     f"Content-Type: text/plain\r\n\r\n".encode() + data + b"\r\n")
        parts.append(f"--{boundary}--\r\n".encode())
        payload = b"".join(parts)
        headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
    else:
        payload = json.dumps(body).encode() if body is not None else None
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=payload, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=300) as resp:
        return json.load(resp)


def upload(built, key, max_tokens, overlap):
    store = api(key, "POST", "/vector_stores", {"name": "Quran Multilingual KB v2",
                                               "metadata": {"source": "tanzil", "format": "v2"}})
    print("vector store", store["id"])
    for path, lang in built:
        f = api(key, "POST", "/files", {"purpose": "assistants"}, files=(path.name, path.read_bytes()))
        api(key, "POST", f"/vector_stores/{store['id']}/files", {
            "file_id": f["id"],
            "attributes": {"lang": lang},
            "chunking_strategy": {"type": "static", "static": {
                "max_chunk_size_tokens": max_tokens, "chunk_overlap_tokens": overlap}},
        })
        print("  added", path.name)
    while True:
        s = api(key, "GET", f"/vector_stores/{store['id']}")
        print("  status", s["status"], s["file_counts"])
        if s["status"] == "completed":
            break
        time.sleep(15)
    return store["id"]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="kb_v2")
    ap.add_argument("--upload", action="store_true")
    ap.add_argument("--chunk-tokens", type=int, default=300)
    ap.add_argument("--overlap", type=int, default=60)
    args = ap.parse_args()
    built = build(HERE / args.out)
    if args.upload:
        key = os.environ.get("OPENAI_API_KEY") or pathlib.Path(
            os.path.expanduser(os.environ["OPENAI_KEY_FILE"])).read_text().strip()
        print("NEW VECTOR STORE:", upload(built, key, args.chunk_tokens, args.overlap))


if __name__ == "__main__":
    sys.exit(main())
