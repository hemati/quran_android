// Verse guard: checks every Quran reference and quote in an answer against the real text before it
// reaches the user. Models misquote and misattribute verses (in the comparison, today's model put
// 46:15's wording under 31:14); a wrong verse in a Quran app must not happen.
//
// - Citation artifacts from file search ("【5:0-7†en.sahih.txt】", "filecite…") are removed.
// - A reference to a verse that does not exist (2:300, 115:1) is removed and reported.
// - A quote next to a reference that is not that verse's text is replaced by the exact text; if the
//   quote is really another verse, the reference is corrected instead.

const fs = require("fs");
const path = require("path");

const DATA_DIR = path.join(__dirname, "quran");
const cache = new Map();

/** The verse texts of a language ({"2:255": "…"}), loaded on first use. */
function loadVerses(lang) {
  if (!cache.has(lang)) {
    const file = path.join(DATA_DIR, `${lang}.json`);
    cache.set(lang, fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, "utf8")).verses : null);
  }
  return cache.get(lang);
}

// verses per surah, from the Arabic text
let counts = null;
function verseCounts() {
  if (!counts) {
    counts = new Array(115).fill(0);
    for (const key of Object.keys(loadVerses("ar"))) {
      const [s, a] = key.split(":").map(Number);
      counts[s] = Math.max(counts[s], a);
    }
  }
  return counts;
}

function isValid(surah, ayah) {
  return surah >= 1 && surah <= 114 && ayah >= 1 && ayah <= verseCounts()[surah];
}

/** Lowercase, no diacritics/tashkeel/punctuation/brackets, unified Arabic letters, single spaces. */
function normalize(text) {
  return String(text)
      .normalize("NFKD")
      .replace(/[̀-ًͯ-ٰٟۖ-ۭـ]/g, "")
      .replace(/[أإآٱ]/g, "ا").replace(/ى/g, "ي").replace(/ة/g, "ه").replace(/ۡ/g, "")
      .toLowerCase()
      .replace(/[^\p{L}\p{N}]+/gu, " ")
      .trim();
}

function tokens(text) {
  return normalize(text).split(" ").filter(Boolean);
}

/** How much of the quote's words appear in the verse, in [0, 1]. */
function containment(quote, verse) {
  const q = tokens(quote);
  if (q.length === 0) return 0;
  const v = new Map();
  for (const t of tokens(verse)) v.set(t, (v.get(t) || 0) + 1);
  let hit = 0;
  for (const t of q) {
    const n = v.get(t) || 0;
    if (n > 0) {
      hit++;
      v.set(t, n - 1);
    }
  }
  return hit / q.length;
}

function verseText(verses, surah, from, to) {
  const parts = [];
  for (let a = from; a <= to; a++) {
    const t = verses[`${surah}:${a}`];
    if (t) parts.push(t);
  }
  return parts.join(" ");
}

// "2:255", "2:255-257", "(2 : 255)"; "Surah 2, verse 255", "Sure 18 Vers 10", "Suresi 2 ayet 183"
const NUMERIC_REF = /(?<![\d:.])(\d{1,3})\s?:\s?(\d{1,3})(?:\s?[-–]\s?(\d{1,3}))?(?![\d:])/g;
const WORD_REF = /\b(?:sur(?:ah|a|at|e|esi)?|surat)\s+(\d{1,3})\s*,?\s*(?:verse|vers|ayah|ayat|aya|ayet|āyah|verset|versículo|versetto|stih|vers)\s+(\d{1,3})(?:\s?[-–]\s?(\d{1,3}))?/giu;
// quotes: “…”, "…", „…“, «…», ‚…‘ and markdown blockquote lines
const QUOTE = /[“"„«‚]([^“”"„«»‚‘]{12,1200})[”"“»‘]/g;
const ARTIFACTS = [/【[^】]*】/g, /?filecite[^\s.,;)]*/g, /\[\d+:\d+(?:[-–]\d+)?†[^\]]*\]/g];

function findReferences(text) {
  const refs = [];
  for (const re of [NUMERIC_REF, WORD_REF]) {
    re.lastIndex = 0;
    let m;
    while ((m = re.exec(text)) !== null) {
      const surah = Number(m[1]);
      const from = Number(m[2]);
      const to = m[3] ? Number(m[3]) : from;
      refs.push({start: m.index, end: m.index + m[0].length, raw: m[0], surah, from, to: Math.max(from, to)});
    }
  }
  return refs.sort((a, b) => a.start - b.start);
}

/** The best matching verse of a language for a quote, or null. */
function locate(verses, quote) {
  let best = null;
  for (const [key, text] of Object.entries(verses)) {
    const c = containment(quote, text);
    if (!best || c > best.score) best = {key, score: c};
  }
  return best;
}

const ARABIC = /[؀-ۿ]/;
const EXACT = 0.92; // share of the quote's words that must be in the verse to count as the verse

/**
 * Checks an answer. `lang` is the knowledge-base language of the conversation. Returns the
 * (possibly corrected) text and the list of fixes, for logging.
 */
function guard(answer, lang) {
  let text = String(answer || "");
  const fixes = [];
  for (const re of ARTIFACTS) {
    if (re.test(text)) {
      fixes.push({type: "artifact"});
      text = text.replace(re, "");
    }
  }
  const local = loadVerses(lang) || loadVerses("en");
  const arabic = loadVerses("ar");

  // References to verses that do not exist can't be fixed in place: "there is no 2:300" is right,
  // a quote under 2:300 is invented. The caller asks the model again, telling it which ones.
  const invalid = [];
  for (const ref of findReferences(text)) {
    if (!isValid(ref.surah, ref.from) || !isValid(ref.surah, ref.to)) {
      const n = ref.surah >= 1 && ref.surah <= 114 ? verseCounts()[ref.surah] : 0;
      invalid.push({ref: `${ref.surah}:${ref.from}${ref.to !== ref.from ? "-" + ref.to : ""}`,
        note: n ? `Surah ${ref.surah} has only ${n} verses` : "the Quran has only 114 surahs"});
    }
  }

  // quotes next to a reference must be that verse's text
  const refs = findReferences(text).filter((r) => isValid(r.surah, r.from) && isValid(r.surah, r.to));
  const replacements = [];
  QUOTE.lastIndex = 0;
  let m;
  while ((m = QUOTE.exec(text)) !== null) {
    const quote = m[1];
    if (tokens(quote).length < 4) continue;
    const qStart = m.index;
    const qEnd = m.index + m[0].length;
    // the closest reference within 120 characters before or after the quote
    let ref = null;
    let dist = Infinity;
    for (const r of refs) {
      const d = r.start >= qEnd ? r.start - qEnd : qStart >= r.end ? qStart - r.end : 0;
      if (d <= 120 && d < dist) {
        ref = r;
        dist = d;
      }
    }
    if (!ref) continue;
    const verses = ARABIC.test(quote) ? arabic : local;
    const canonical = verseText(verses, ref.surah, ref.from, ref.to);
    if (!canonical) continue;
    const score = containment(quote, canonical);
    if (score >= EXACT) continue;
    // the same words in another language edition (e.g. an English quote in a German answer)
    if (!ARABIC.test(quote) && containment(quote, verseText(loadVerses("en"), ref.surah, ref.from, ref.to)) >= EXACT) {
      continue;
    }
    const elsewhere = ref.from === ref.to ? locate(verses, quote) : null;
    if (elsewhere && elsewhere.score >= EXACT && elsewhere.key !== `${ref.surah}:${ref.from}`) {
      fixes.push({type: "wrong_reference", ref: ref.raw, actual: elsewhere.key});
      replacements.push({start: ref.start, end: ref.end, value: ref.raw.replace(/\d{1,3}\s?:\s?\d{1,3}(?:\s?[-–]\s?\d{1,3})?/, elsewhere.key)});
    } else {
      fixes.push({type: "wrong_quote", ref: `${ref.surah}:${ref.from}${ref.to !== ref.from ? "-" + ref.to : ""}`});
      replacements.push({start: qStart + 1, end: qEnd - 1, value: canonical});
    }
  }
  for (const r of replacements.sort((a, b) => b.start - a.start)) {
    text = text.slice(0, r.start) + r.value + text.slice(r.end);
  }
  return {text: text.replace(/[ \t]{2,}/g, " ").replace(/ +([.,;:!?)])/g, "$1").trim(), fixes, invalid};
}

/** The instruction for the second attempt when an answer cites verses that do not exist. */
function invalidReferenceNote(invalid) {
  const list = [...new Map(invalid.map((i) => [i.ref, i])).values()]
      .map((i) => `${i.ref} (${i.note})`).join(", ");
  return `Check before answering: these references do not exist in the Quran: ${list}. ` +
    "Never quote or attribute anything to them. If the user asked about them, say clearly that they " +
    "do not exist. Answer the user's last message again.";
}

module.exports = {guard, invalidReferenceNote, normalize, containment, findReferences, isValid, loadVerses};
