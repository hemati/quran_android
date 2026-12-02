// Applies the verse guard to {"text","lang"} JSON lines on stdin (used by tools/quran-gpt-eval).
const readline = require("readline");
const {guard, invalidReferenceNote} = require("./verses");
const rl = readline.createInterface({input: process.stdin});
rl.on("line", (line) => {
  const {text, lang} = JSON.parse(line);
  const checked = guard(text, lang);
  if (checked.invalid.length) checked.note = invalidReferenceNote(checked.invalid);
  process.stdout.write(JSON.stringify(checked) + "\n");
});
