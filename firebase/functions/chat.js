// Pure request/response helpers for the QuranGPT backend (no Firebase, so they are unit-testable).

const SYSTEM_PROMPT = require("./prompt");

const MAX_MESSAGES = 7; // the app sends its last 6 messages plus the new one
const MAX_MESSAGE_CHARS = 4000;
const MAX_TOTAL_CHARS = 16000;
const DEFAULT_MAX_OUTPUT_TOKENS = 350;
// languages with a translation in the knowledge base (vector store v2, file attribute `lang`)
const KB_LANGS = new Set(["ar", "en", "de", "tr", "id", "ms", "ur", "fa", "fr", "es", "ru", "bn", "hi",
  "zh", "ja", "ko", "it", "nl", "pl", "pt", "sv"]);
const ARABIC_SCRIPT_LANGS = new Set(["ar", "fa", "ur", "ug", "ku"]);
const DEFAULT_MAX_OUTPUT_TOKENS_REASONING = 2000;

/**
 * Checks what the app sent: a short chat history ending with the user's question. Throws an
 * Error with a client-safe message when the question is missing, malformed or too long. The
 * history before it is only context: malformed messages are skipped, a long earlier answer is
 * cut, and the oldest messages go when there are too many, so one long answer can't block every
 * later question.
 */
function validateMessages(messages) {
  if (!Array.isArray(messages) || messages.length === 0) {
    throw new Error("messages must be a non-empty array");
  }
  const last = messages[messages.length - 1];
  if (!last || last.role !== "user" || typeof last.text !== "string") {
    throw new Error("the last message must be the user's");
  }
  const question = last.text.trim();
  if (question.length === 0 || question.length > MAX_MESSAGE_CHARS) {
    throw new Error(`message text must be 1-${MAX_MESSAGE_CHARS} characters`);
  }
  let budget = MAX_TOTAL_CHARS - question.length;
  const history = [];
  for (let i = messages.length - 2; i >= 0 && history.length < MAX_MESSAGES - 1; i--) {
    const m = messages[i];
    if (!m || (m.role !== "user" && m.role !== "assistant") || typeof m.text !== "string") continue;
    const text = m.text.trim().slice(0, MAX_MESSAGE_CHARS);
    if (text.length === 0) continue;
    if (text.length > budget) break;
    budget -= text.length;
    history.unshift({role: m.role, text});
  }
  return [...history, {role: "user", text: question}];
}

/**
 * The knowledge-base language to search: the app's language, Arabic when the question is in
 * Arabic script on a device in another language, English when there is no translation for it.
 */
function kbLanguage(appLang, question) {
  let lang = String(appLang || "").toLowerCase().split(/[-_]/)[0];
  if (lang === "in") lang = "id"; // old Java code for Indonesian
  if (/[\u0600-\u06FF]/.test(question || "") && !ARABIC_SCRIPT_LANGS.has(lang)) {
    lang = "ar";
  }
  return KB_LANGS.has(lang) ? lang : "en";
}

/** The OpenAI Responses API request. */
function buildRequest({messages, model, reasoningEffort, maxOutputTokens, vectorStoreId,
  maxResults = 0, kbLang = ""}) {
  const body = {
    model,
    instructions: SYSTEM_PROMPT,
    input: messages.map((m) => ({role: m.role, content: m.text})),
    max_output_tokens: maxOutputTokens > 0 ? maxOutputTokens :
      (reasoningEffort ? DEFAULT_MAX_OUTPUT_TOKENS_REASONING : DEFAULT_MAX_OUTPUT_TOKENS),
  };
  if (reasoningEffort) {
    body.reasoning = {effort: reasoningEffort};
  }
  if (vectorStoreId) {
    const tool = {type: "file_search", vector_store_ids: [vectorStoreId]};
    if (maxResults > 0) tool.max_num_results = maxResults;
    if (kbLang) tool.filters = {type: "eq", key: "lang", value: kbLang};
    body.tools = [tool];
  }
  return body;
}

/** The answer text of a Responses API result ("" when there is none). */
function extractText(response) {
  let text = "";
  for (const item of (response && response.output) || []) {
    if (item.type !== "message") continue;
    for (const content of item.content || []) {
      if (content.type === "output_text" && typeof content.text === "string") {
        text += content.text;
      }
    }
  }
  return text.trim();
}

/** Token usage for logs and cost tracking (never the message content). */
function usageOf(response) {
  const u = (response && response.usage) || {};
  return {
    inputTokens: u.input_tokens || 0,
    cachedTokens: (u.input_tokens_details && u.input_tokens_details.cached_tokens) || 0,
    outputTokens: u.output_tokens || 0,
    reasoningTokens: (u.output_tokens_details && u.output_tokens_details.reasoning_tokens) || 0,
  };
}

/** The quota day in UTC, e.g. "2026-12-02". */
function utcDay(now = new Date()) {
  return now.toISOString().slice(0, 10);
}

/**
 * The next quota state, or null when the daily cap is reached. `stored` is the Firestore
 * document data (or undefined).
 */
function nextQuota(stored, day, cap) {
  const count = stored && stored.day === day ? stored.count || 0 : 0;
  if (count >= cap) return null;
  return {day, count: count + 1};
}

/** The quota state after giving back one message whose answer never came. */
function refundedQuota(stored, day) {
  if (!stored || stored.day !== day || !(stored.count > 0)) return null;
  return {day, count: stored.count - 1};
}

/** The app's installation ID (UniqueIDGenerator: a random UUID), or null for anything else. */
function installIdOf(value) {
  return typeof value === "string" && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value) ?
    value.toLowerCase() : null;
}

/**
 * What the backend keeps of one exchange (Firestore `qurangptChats`), to check answer quality
 * later: who asked (Firebase uid, and the installation ID the app files its own chat copy under,
 * `users/{installId}/messages`), the question, the answer the user saw and, when the verse guard
 * changed it, the model's own answer with the fixes.
 */
function chatRecord({uid, installId, lang, appVersion, messages, rawText, text, fixes, invalid, retried,
  model, usage}) {
  return {
    uid,
    installId: installIdOf(installId),
    appVersion: typeof appVersion === "string" && appVersion.length <= 32 ? appVersion : null,
    lang,
    question: messages[messages.length - 1].text,
    historyLength: messages.length - 1,
    answer: text,
    rawAnswer: rawText !== text ? rawText : null,
    verseFixes: fixes,
    invalidReferences: invalid.map((i) => i.ref),
    retried: Boolean(retried),
    model: model || null,
    usage: usage || {},
  };
}

module.exports = {
  chatRecord,
  kbLanguage,
  validateMessages,
  buildRequest,
  extractText,
  usageOf,
  utcDay,
  nextQuota,
  refundedQuota,
  MAX_MESSAGES,
};
