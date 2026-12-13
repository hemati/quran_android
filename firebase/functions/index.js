// QuranGPT backend for Rattil. The OpenAI key lives in Secret Manager instead of the app: before,
// the app fetched it from Remote Config, where anyone could read it.
//
// Every call needs a valid App Check token (Play Integrity: a genuine app from Play on a genuine
// device) and a Firebase Auth user (anonymous). A per-user daily cap on the server bounds the
// cost even if a client is tampered with; the app keeps its own, lower limit and paywall.
// Pro subscribers (Play purchase token checked with the Play Developer API, pro.js) get a much
// higher cap: the paywall promises them unlimited chats, the cap only stops abuse.

const {onCall, HttpsError} = require("firebase-functions/v2/https");
const logger = require("firebase-functions/logger");
const {initializeApp} = require("firebase-admin/app");
const {getFirestore, FieldValue} = require("firebase-admin/firestore");
const chat = require("./chat");
const verses = require("./verses");
const pro = require("./pro");

initializeApp();

// The verse guard checks answers against the Quran texts in quran/ (generated, not in git, see
// .gcloudignore). Without them it could check nothing, so the function does not start at all.
if (!verses.loadVerses("en") || !verses.loadVerses("ar")) {
  throw new Error("Quran texts missing in quran/: run tools/quran-gpt-eval/build_verse_data.py");
}

// Configuration through environment variables, so model and limits change with a redeploy
// (`gcloud functions deploy ... --update-env-vars QURANGPT_MODEL=...`) without an app update.
// OPENAI_API_KEY comes from Secret Manager (`--set-secrets`).
// The defaults are the setup that won the blind comparison of 2026-12-02 (tools/quran-gpt-eval):
// gpt-6.1-terra without reasoning, knowledge base v2 with 8 hits from the user's language.
const config = () => ({
  model: process.env.QURANGPT_MODEL || "gpt-6.1-terra",
  reasoningEffort: process.env.QURANGPT_REASONING_EFFORT ?? "none",
  maxOutputTokens: parseInt(process.env.QURANGPT_MAX_OUTPUT_TOKENS || "0", 10) || 0,
  vectorStoreId: process.env.QURANGPT_VECTOR_STORE_ID || "vs_6b1084e6be188191a01a423d752b1b1a",
  dailyCap: parseInt(process.env.QURANGPT_DAILY_CAP || "60", 10) || 60,
  // fair use for Pro ("unlimited chats"): far above what a person asks in a day
  proDailyCap: parseInt(process.env.QURANGPT_PRO_DAILY_CAP || "500", 10) || 500,
  // knowledge base v2: file_search hits per answer, and searching only the user's language
  maxResults: parseInt(process.env.QURANGPT_MAX_RESULTS || "8", 10) || 0,
  langFilter: process.env.QURANGPT_KB_LANG_FILTER !== "0",
});

const QUOTA_COLLECTION = "qurangptQuota";
// every exchange, with the user it belongs to, so answer quality can be checked (chat.chatRecord)
const CHATS_COLLECTION = "qurangptChats";

// key: the user's UID, or pro.quotaKey() for a subscription's own allowance
async function consumeQuota(key, cap) {
  const db = getFirestore();
  const ref = db.collection(QUOTA_COLLECTION).doc(key);
  await db.runTransaction(async (tx) => {
    const snap = await tx.get(ref);
    const next = chat.nextQuota(snap.exists ? snap.data() : undefined, chat.utcDay(), cap);
    if (!next) {
      throw new HttpsError("resource-exhausted", "Daily limit reached");
    }
    tx.set(ref, {...next, updatedAt: FieldValue.serverTimestamp()});
  });
}

async function refundQuota(key) {
  const db = getFirestore();
  const ref = db.collection(QUOTA_COLLECTION).doc(key);
  try {
    await db.runTransaction(async (tx) => {
      const snap = await tx.get(ref);
      const next = chat.refundedQuota(snap.exists ? snap.data() : undefined, chat.utcDay());
      if (next) tx.set(ref, {...next, updatedAt: FieldValue.serverTimestamp()});
    });
  } catch (e) {
    logger.warn("quota refund failed", {key, error: String(e)});
  }
}

async function askOpenAI(quotaKey, body) {
  try {
    const res = await fetch("https://api.openai.com/v1/responses", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${process.env.OPENAI_API_KEY}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(25000),
    });
    const response = await res.json();
    if (!res.ok) {
      logger.error("openai error", {status: res.status, error: response && response.error});
      throw new HttpsError("unavailable", "QuranGPT is not available at the moment");
    }
    return response;
  } catch (e) {
    await refundQuota(quotaKey);
    if (e instanceof HttpsError) throw e;
    logger.error("openai request failed", {error: String(e)});
    throw new HttpsError("unavailable", "QuranGPT is not available at the moment");
  }
}

exports.quranGptChat = onCall({
  region: "europe-west1",
  enforceAppCheck: true,
  secrets: ["OPENAI_API_KEY"],
  timeoutSeconds: 60,
  memory: "256MiB",
  maxInstances: 20,
}, async (request) => {
  const uid = request.auth && request.auth.uid;
  if (!uid) {
    throw new HttpsError("unauthenticated", "Sign-in required");
  }
  let messages;
  try {
    messages = chat.validateMessages(request.data && request.data.messages);
  } catch (e) {
    throw new HttpsError("invalid-argument", e.message);
  }

  const cfg = config();
  // Everyone first uses the free daily cap of their user. A Pro subscriber who used it up goes on
  // with the subscription's own allowance, checked with Play only then (most users never get there).
  let quotaKey = uid;
  let isPro = false;
  try {
    await consumeQuota(uid, cfg.dailyCap);
  } catch (e) {
    const purchaseToken = pro.tokenOf(request.data && request.data.purchaseToken);
    if (!(e instanceof HttpsError && e.code === "resource-exhausted") || !purchaseToken) throw e;
    isPro = await pro.isPro(purchaseToken, {db: getFirestore(), logger, uid});
    if (!isPro) throw e;
    quotaKey = pro.quotaKey(purchaseToken);
    await consumeQuota(quotaKey, cfg.proDailyCap);
  }

  const lang = chat.kbLanguage(request.data && request.data.lang, messages[messages.length - 1].text);
  const body = chat.buildRequest({messages, ...cfg, kbLang: cfg.langFilter ? lang : ""});

  let response;
  let checked;
  let retried = false;
  for (let attempt = 0; attempt < 2; attempt++) {
    retried = attempt > 0;
    response = await askOpenAI(quotaKey, body);
    // every verse reference and quote is checked against the real text before it reaches the user
    checked = verses.guard(chat.extractText(response), lang);
    if (checked.invalid.length === 0) break;
    // a verse that does not exist was cited: ask once more, telling the model which ones
    body.input = [...body.input, {role: "developer", content: verses.invalidReferenceNote(checked.invalid)}];
  }

  const text = checked.text;
  const usage = chat.usageOf(response);
  // the log gets usage and fix types only; the conversation goes to Firestore (qurangptChats)
  logger.info("qurangpt answer", {model: response.model, ...usage, empty: !text, quotaTier: isPro ? "pro" : "free",
    verseFixes: checked.fixes.map((f) => f.type), invalidReferences: checked.invalid.length});
  if (!text) {
    await refundQuota(quotaKey);
    throw new HttpsError("unavailable", "QuranGPT gave no answer");
  }
  try {
    await getFirestore().collection(CHATS_COLLECTION).add({
      ...chat.chatRecord({uid, installId: request.data.installId, appVersion: request.data.appVersion, lang,
        messages, rawText: chat.extractText(response), text, fixes: checked.fixes, invalid: checked.invalid,
        retried, model: response.model, usage}),
      createdAt: FieldValue.serverTimestamp(),
    });
  } catch (e) {
    // the user still gets the answer; only the copy for checking answer quality is missing
    logger.warn("chat not stored", {error: String(e)});
  }
  return {text, model: response.model, usage};
});
