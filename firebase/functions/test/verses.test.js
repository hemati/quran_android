const test = require("node:test");
const assert = require("node:assert/strict");
const {guard, invalidReferenceNote, isValid, findReferences, normalize} = require("../verses");

test("knows which verses exist", () => {
  assert.equal(isValid(2, 286), true);
  assert.equal(isValid(2, 287), false);
  assert.equal(isValid(115, 1), false);
  assert.equal(isValid(1, 7), true);
});

test("finds numeric and written references", () => {
  const refs = findReferences("See 2:255, Sure 18 Vers 10 and (3 : 7) or 2:153-157.");
  assert.deepEqual(refs.map((r) => [r.surah, r.from, r.to]), [[2, 255, 255], [18, 10, 10], [3, 7, 7], [2, 153, 157]]);
});

test("keeps an exact quote", () => {
  const answer = 'Allah says: "Allah does not charge a soul except [with that within] its capacity." (2:286)';
  const {text, fixes} = guard(answer, "en");
  assert.equal(fixes.length, 0);
  assert.equal(text, answer);
});

test("replaces a quote that is not the cited verse's text", () => {
  // invented wording under a real reference
  const {text, fixes} = guard('The Quran says "Help one another against the unbelievers in every land." (1:5)', "en");
  assert.equal(fixes[0].type, "wrong_quote");
  assert.match(text, /It is You we worship and You we ask for help/);
  assert.doesNotMatch(text, /unbelievers in every land/);
});

test("corrects the reference when the quote is another verse", () => {
  // 2:286's words cited as 2:285
  const {text, fixes} = guard('"Allah does not charge a soul except [with that within] its capacity." (2:285)', "en");
  assert.equal(fixes[0].type, "wrong_reference");
  assert.equal(fixes[0].actual, "2:286");
  assert.match(text, /\(2:286\)/);
});

test("checks Arabic quotes against the Arabic text", () => {
  const ok = guard("قال تعالى: «قُلْ هُوَ ٱللَّهُ أَحَدٌ» (112:1)", "ar");
  assert.equal(ok.fixes.length, 0);
  const wrong = guard("قال تعالى: «لم يولد ولم يولد ولم يكن له شيء» (112:3)", "ar");
  assert.equal(wrong.fixes[0].type, "wrong_quote");
});

test("checks German quotes against the German translation", () => {
  const {fixes} = guard("„Im Namen Allahs, des Allerbarmers, des Barmherzigen.“ (1:1)", "de");
  assert.equal(fixes.length, 0);
});

test("reports references to verses that do not exist and removes file-search artifacts", () => {
  const {text, fixes, invalid} = guard("As stated in 2:300【15:2:255†id.indonesian.txt】, be patient.", "en");
  assert.deepEqual(fixes.map((f) => f.type), ["artifact"]);
  assert.deepEqual(invalid, [{ref: "2:300", note: "Surah 2 has only 286 verses"}]);
  assert.doesNotMatch(text, /†/);
  // a correct "it does not exist" answer stays readable
  const ok = guard("Einen Vers 2:300 gibt es nicht, Sure 2 hat 286 Verse.", "de");
  assert.equal(ok.text, "Einen Vers 2:300 gibt es nicht, Sure 2 hat 286 Verse.");
  assert.match(invalidReferenceNote(ok.invalid), /2:300 \(Surah 2 has only 286 verses\)/);
  assert.match(invalidReferenceNote(guard("Surah 115, verse 1", "en").invalid), /only 114 surahs/);
});

test("leaves quotes without a nearby reference alone", () => {
  const answer = 'Al-Fatiha means "the opening one" and is recited in every prayer.';
  assert.equal(guard(answer, "en").text, answer);
});

test("normalizes diacritics and Arabic letter forms", () => {
  assert.equal(normalize("Al-Fātiḥah"), "al fatihah");
  assert.equal(normalize("ٱللَّهُ أَحَدٌ"), "الله احد");
});

// found in the multi-turn comparison: the guard must never make a correct answer wrong

test("pairs each quote with the reference right after it", () => {
  const answer = "- “Woe to those who give less [than due],” (83:1) “Who, when they take a measure from people, " +
    "take in full.” (83:2) “But if they give by measure or by weight to them, they cause loss.” (83:3)";
  const {text, fixes} = guard(answer, "en");
  assert.deepEqual(fixes, []);
  assert.equal(text, answer);
});

test("pairs each quote with the reference right before it in a list", () => {
  const answer = "- 2:153: “O you who have believed, seek help through patience and prayer.”\n" +
    "- 2:155: “And We will surely test you with something of fear and hunger”";
  const {text, fixes} = guard(answer, "en");
  assert.deepEqual(fixes, []);
  assert.equal(text, answer);
});

test("keeps an exact quote next to the next verse's reference on the following line", () => {
  const answer = "“Dia tiada beranak dan tidak pula diperanakkan,” (112:3)\n" +
    "“dan tidak ada seorangpun yang setara dengan Dia.” (112:4)";
  assert.deepEqual(guard(answer, "id").fixes, []);
});

test("checks a quote in English against the English text when the app is in another language", () => {
  assert.deepEqual(guard("“Nor is there to Him any equivalent.” (112:4)", "id").fixes, []);
  // a loose English wording is replaced by the English text, not the app language's
  const {text, fixes} = guard("“And there is none comparable to Him at all in any way.” (112:4)", "id");
  assert.equal(fixes[0].type, "wrong_quote");
  assert.match(text, /Nor is there to Him any equivalent/);
  assert.doesNotMatch(text, /setara/);
  assert.doesNotMatch(text, /equivalent"/); // no stray quotation mark from the source text
});

test("keeps inner quotation marks inside a quote and finds a quote spanning two verses", () => {
  const answer = "“And He is the Knowing Creator. His command is only when He intends a thing that He says " +
    "to it, ‘Be,’ and it is.” (36:81)";
  const {text, fixes} = guard(answer, "en");
  assert.equal(fixes.length, 1);
  assert.equal(fixes[0].type, "wrong_reference");
  assert.equal(fixes[0].actual, "36:81-82");
  assert.equal(text, answer.replace("(36:81)", "(36:81-82)"));
});

test("leaves a hadith quote alone when a verse reference is only somewhere nearby", () => {
  const answer = "The Prophet ﷺ said: “The best of you are those who learn the Quran and teach it.” " +
    "(Bukhari 5027). Allah also says in 96:1 to read.";
  const {text, fixes} = guard(answer, "en");
  assert.deepEqual(fixes, []);
  assert.equal(text, answer);
});

test("replaces a slightly altered quote of one verse instead of stretching the reference", () => {
  // 2:192 begins "And if they cease"; a longer run (2:191-192) would hold "But" too
  const {text, fixes} = guard("“But if they cease, then indeed Allah is Forgiving and Merciful.” (2:192)", "en");
  assert.equal(fixes.length, 1);
  assert.equal(fixes[0].type, "wrong_quote");
  assert.match(text, /^“And if they cease, then indeed, Allah is Forgiving and Merciful\.” \(2:192\)$/);
});

test("accepts Arabic quotes in simple spelling and Urdu quotes in an Urdu answer", () => {
  // the Uthmani text spells these يٰٓأيها / الصلوٰة / الصٰبرين
  assert.deepEqual(guard("«يا أيها الذين آمنوا استعينوا بالصبر والصلاة إن الله مع الصابرين» (2:153)", "en").fixes, []);
  const urdu = guard("“اور کوئی کہتا ہے کہ اے ہمارے رب! ہمیں دنیا میں بھی بھلائی دے اور آخرت میں بھی بھلائی، " +
    "اور آگ کے عذاب سے ہمیں بچا” (2:201)", "ur");
  assert.notEqual(urdu.fixes[0]?.type, "wrong_reference");
  assert.doesNotMatch(urdu.text, /ربنا/); // never swapped for the Arabic original
});

test("never puts the Basmala into verse 1 of a surah", () => {
  const {text, fixes} = guard("“ألم تر كيف فعل ربك بأصحاب الفيل” (105:1)", "en");
  assert.deepEqual(fixes, []);
  const wrong = guard("“ألم تر كيف فعل ربك بقوم عاد وثمود والفيل” (105:1)", "en");
  assert.equal(wrong.fixes[0].type, "wrong_quote");
  assert.doesNotMatch(wrong.text, /بسم|بِسْمِ|بِسمِ/);
  assert.equal(text, "“ألم تر كيف فعل ربك بأصحاب الفيل” (105:1)");
});

test("removes a citation artifact cut off at the end of the answer", () => {
  const {text, fixes} = guard("She is honoured above the women of the worlds (3:42). 【2:2, 2:3, 2:4,", "en");
  assert.equal(fixes[0].type, "artifact");
  assert.equal(text, "She is honoured above the women of the worlds (3:42).");
});

test("leaves a reference alone that is not right next to a quote from another verse", () => {
  // the answer names 2:191 for one point and quotes "the preceding verse" (2:190) for another
  const answer = "For example, Quran 2:191 speaks of killing opponents wherever they are encountered, but the " +
    "preceding verse identifies those being fought as “those who fight you” and prohibits transgression.";
  const {text, fixes} = guard(answer, "en");
  assert.deepEqual(fixes, []);
  assert.equal(text, answer);
});
