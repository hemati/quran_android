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
