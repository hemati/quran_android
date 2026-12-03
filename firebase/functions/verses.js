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
// quotes: “…”, „…“, "…", «…» and the Quran's ﴿…﴾; quotation marks inside a quote (‘Be,’) stay part of it
const QUOTES = [/“([^“”\n]{12,1200})”/g, /„([^„“”\n]{12,1200})[“”]/g, /"([^"\n]{12,1200})"/g,
  /«([^«»\n]{12,1200})»/g, /﴿([^﴿﴾]{4,1200})﴾/g];
const ARTIFACTS = [/【[^】]*】/g, /【[^】]*$/g, /?filecite[^\s.,;)]*/g, /\[\d+:\d+(?:[-–]\d+)?†[^\]]*\]/g];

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

function findQuotes(text) {
  const all = [];
  for (const re of QUOTES) {
    re.lastIndex = 0;
    let m;
    while ((m = re.exec(text)) !== null) all.push({start: m.index, end: m.index + m[0].length, quote: m[1]});
  }
  all.sort((a, b) => a.start - b.start || b.end - a.end);
  const quotes = [];
  for (const q of all) {
    if (!quotes.length || q.start >= quotes[quotes.length - 1].end) quotes.push(q);
  }
  return quotes;
}

const NEAR = 40;
// what may stand between a quote and its own reference: a line break or a new sentence may not
function tight(gap) {
  if (gap.length > NEAR || /\n/.test(gap) || /[.!?]\s/.test(gap)) return null;
  return (gap.match(/\p{L}/gu) || []).length;
}

/**
 * The reference a quote is attributed to: the one right after it ("…" (2:255)) or right before it
 * (2:255: "…"), whichever has less text in between (after wins a tie, as the prompt asks for that
 * form); else, loosely, the closest one within 120 characters with no other quote in between.
 */
function pairReference(text, quotes, i, refs) {
  const q = quotes[i];
  const prevEnd = i > 0 ? quotes[i - 1].end : 0;
  const nextStart = i + 1 < quotes.length ? quotes[i + 1].start : text.length;
  const after = refs.find((r) => r.start >= q.end && r.start <= nextStart);
  const before = refs.filter((r) => r.end <= q.start && r.start >= prevEnd).pop();
  const afterGap = after ? tight(text.slice(q.end, after.start)) : null;
  const beforeGap = before ? tight(text.slice(before.end, q.start)) : null;
  if (afterGap !== null && (beforeGap === null || afterGap <= beforeGap)) return {ref: after, strict: true};
  if (beforeGap !== null) return {ref: before, strict: true};
  let loose = null;
  for (const r of [after, before]) {
    if (!r) continue;
    const d = r.start >= q.end ? r.start - q.end : q.start - r.end;
    if (d <= 120 && (!loose || d < loose.d)) loose = {ref: r, strict: false, d};
  }
  return loose;
}

/**
 * Two or three verses around the cited ones that together contain the quote (a quote running over a
 * verse end), or null. Only when no single verse nearly matches: a slightly altered quote of one verse
 * would otherwise "fit" a longer run just because it holds more words.
 */
function locateNear(verses, quote, ref) {
  const lo = Math.max(1, ref.from - 2);
  const hi = ref.to + 2;
  for (let a = lo; a <= hi; a++) {
    if (isValid(ref.surah, a) && containment(quote, verses[`${ref.surah}:${a}`] || "") >= 0.8) return null;
  }
  for (let len = 2; len <= 3; len++) {
    let best = null;
    for (let from = lo; from + len - 1 <= hi; from++) {
      const to = from + len - 1;
      if (!isValid(ref.surah, from) || !isValid(ref.surah, to)) continue;
      const score = containment(quote, verseText(verses, ref.surah, from, to));
      if (score >= EXACT && (!best || score > best.score)) best = {key: `${ref.surah}:${from}-${to}`, score};
    }
    if (best) return best;
  }
  return null;
}

/** A verse text to put between quotation marks: its own double quotes become single ones. */
function insertable(verse) {
  let t = String(verse).trim();
  if ((t.match(/"/g) || []).length % 2) t = t.replace(/"/g, "");
  if ((t.match(/“/g) || []).length !== (t.match(/”/g) || []).length) t = t.replace(/[“”]/g, "");
  return t.replace(/"([^"]*)"/g, "‘$1’").replace(/“/g, "‘").replace(/”/g, "’").replace(/„/g, "‚")
      .replace(/«/g, "‹").replace(/»/g, "›");
}

const ARABIC = /[؀-ۿ]/;
const ARABIC_SCRIPT_TRANSLATIONS = new Set(["ur", "fa"]);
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
  const quotes = findQuotes(text);
  const replacements = [];
  quotes.forEach((q, i) => {
    if (tokens(q.quote).length < 4) return;
    const pairing = pairReference(text, quotes, i, refs);
    if (!pairing) return;
    const {ref, strict} = pairing;
    const editions = (ARABIC.test(q.quote) ?
      // the Quran in Uthmani and in simple spelling; Urdu and Persian translations share the script
      ["ar", "ar-simple", ...(ARABIC_SCRIPT_TRANSLATIONS.has(lang) ? [lang] : [])] :
      [loadVerses(lang) ? lang : "en", "en"]).filter((ed, i, all) => loadVerses(ed) && all.indexOf(ed) === i);
    // the edition the quote is in: the one whose text of the cited verse shares most of its words
    let best = null;
    for (const ed of editions) {
      const canonical = verseText(loadVerses(ed), ref.surah, ref.from, ref.to);
      const score = containment(q.quote, canonical);
      if (canonical && (!best || score > best.score)) best = {ed, canonical, score};
    }
    if (!best || best.score >= EXACT) return;
    // a quote only loosely tied to a reference may be something else (a hadith, a scholar's words)
    if (!strict && best.score < 0.5) return;
    const verses = loadVerses(best.ed);
    // a reference further away may be about something else ("2:191 says …, but the preceding verse
    // calls them “those who fight you”"): a quote that is the exact text of some verse stays as it is
    if (!strict) {
      const anywhere = locate(verses, q.quote);
      if (anywhere && anywhere.score >= EXACT) return;
    }
    const single = ref.from === ref.to ? locate(verses, q.quote) : null;
    const actual = single && single.score >= EXACT ? single : locateNear(verses, q.quote, ref);
    const cited = `${ref.surah}:${ref.from}${ref.to !== ref.from ? "-" + ref.to : ""}`;
    if (actual && actual.score >= EXACT && actual.key !== cited) {
      fixes.push({type: "wrong_reference", ref: ref.raw, actual: actual.key});
      replacements.push({start: ref.start, end: ref.end,
        value: ref.raw.replace(/\d{1,3}\s?:\s?\d{1,3}(?:\s?[-–]\s?\d{1,3})?/, actual.key)});
    } else {
      fixes.push({type: "wrong_quote", ref: cited});
      replacements.push({start: q.start + 1, end: q.end - 1, value: insertable(best.canonical)});
    }
  });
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
