// Pro subscribers: the paywall promises them unlimited chats, the backend gave them the same daily
// cap as everyone else. The app now sends its Play purchase token; the backend checks it with the
// Google Play Developer API and keeps the result for a while (Firestore `qurangptPro`, keyed by a
// hash of the token), so not every question costs an API call.
//
// The function's service account needs access to the app in the Play Console ("View financial
// data"). Without it every check fails and Pro users keep the normal cap, as before.

const crypto = require("crypto");

const PACKAGE_NAME = "com.appcoholic.quran";
// the same IDs as SubscriptionDialog / PagerActivity.PRO_SKUS in the app
const PRO_PRODUCTS = new Set(["qurangpt_subscription", "qurangpt_subscription_yearly"]);
// CANCELED: auto-renew is off, but the paid period still runs until expiryTime
const ENTITLED_STATES = new Set([
  "SUBSCRIPTION_STATE_ACTIVE",
  "SUBSCRIPTION_STATE_IN_GRACE_PERIOD",
  "SUBSCRIPTION_STATE_CANCELED",
]);
const RECHECK_MS = 6 * 60 * 60 * 1000; // a confirmed subscription is asked again after 6 h
const NEGATIVE_RECHECK_MS = 60 * 60 * 1000; // a token that is not (or no longer) Pro after 1 h
const MAX_TOKEN_LENGTH = 4096;
const COLLECTION = "qurangptPro";
// Play lookups a user may cause per day for tokens without a fresh stored answer: the lookup only
// runs once the free cap is used up, and random tokens must not turn into unbounded API calls
const MAX_CHECKS_PER_USER_PER_DAY = 5;
const CHECKS_COLLECTION = "qurangptProChecks";
const PLAY_TIMEOUT_MS = 5000; // the chat itself may need two OpenAI calls within the 60 s deadline

/** The purchase token from the request, or null for anything that cannot be one. */
function tokenOf(value) {
  return typeof value === "string" && value.length > 0 && value.length <= MAX_TOKEN_LENGTH ? value : null;
}

/**
 * Until when (ms since epoch) a Play subscriptionsv2 resource entitles to Pro; 0 if it does not.
 * Only Rattil's Pro products count, and only line items that have not expired.
 */
function proUntil(subscription, now) {
  if (!subscription || !ENTITLED_STATES.has(subscription.subscriptionState)) return 0;
  let until = 0;
  for (const item of subscription.lineItems || []) {
    if (!item || !PRO_PRODUCTS.has(item.productId)) continue;
    const expiry = Date.parse(item.expiryTime);
    if (expiry > now && expiry > until) until = expiry;
  }
  return until;
}

/** What a stored check says: true or false while it is fresh enough, undefined to ask Play again. */
function cachedPro(record, now) {
  if (!record || typeof record.checkedAt !== "number") return undefined;
  const age = now - record.checkedAt;
  if (age < 0) return undefined;
  if (record.proUntil > 0) {
    // a confirmed subscription; once its stored expiry passes it may have renewed: ask again
    return record.proUntil > now && age < RECHECK_MS ? true : undefined;
  }
  return age < NEGATIVE_RECHECK_MS ? false : undefined;
}

function tokenKey(token) {
  return crypto.createHash("sha256").update(token).digest("hex");
}

/**
 * The quota document a verified subscription uses once its user's free cap is spent: one per
 * purchase, so a token shared between installations doesn't multiply the Pro allowance.
 */
function quotaKey(token) {
  return `pro_${tokenKey(token)}`;
}

/** The next per-user lookup counter, or null when the user's lookups for today are used up. */
function nextCheckCount(stored, day) {
  const count = stored && stored.day === day ? stored.count || 0 : 0;
  if (count >= MAX_CHECKS_PER_USER_PER_DAY) return null;
  return {day, count: count + 1};
}

/** The subscription from the Play Developer API (purchases.subscriptionsv2.get). */
async function fetchSubscription(token) {
  // loaded here, so the tests of the pure functions above need no installed dependencies
  const {GoogleAuth} = require("google-auth-library");
  const auth = new GoogleAuth({scopes: ["https://www.googleapis.com/auth/androidpublisher"]});
  const client = await auth.getClient();
  const res = await client.request({
    url: `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${PACKAGE_NAME}` +
      `/purchases/subscriptionsv2/tokens/${encodeURIComponent(token)}`,
    timeout: PLAY_TIMEOUT_MS,
  });
  return res.data;
}

/** Whether Play reports this status for a token that does not exist (not a failure of the check). */
function isUnknownToken(error) {
  const status = error && error.response && error.response.status;
  return status === 400 || status === 404 || status === 410;
}

/** Counts one Play lookup for the user; false when today's lookups are used up. */
async function allowCheck(db, uid, day) {
  const ref = db.collection(CHECKS_COLLECTION).doc(uid);
  // the result of the attempt that committed: Firestore may run the callback more than once
  return db.runTransaction(async (tx) => {
    const snap = await tx.get(ref);
    const next = nextCheckCount(snap.exists ? snap.data() : undefined, day);
    if (!next) return false;
    tx.set(ref, next);
    return true;
  });
}

/** Gives a lookup slot back, after a failure that was Play's or the network's, not the token's. */
async function refundCheck(db, uid, day) {
  const ref = db.collection(CHECKS_COLLECTION).doc(uid);
  await db.runTransaction(async (tx) => {
    const snap = await tx.get(ref);
    const stored = snap.exists ? snap.data() : undefined;
    if (stored && stored.day === day && stored.count > 0) tx.set(ref, {day, count: stored.count - 1});
  });
}

/** A timeout, network error or Play 5xx: says nothing about the token. */
function isTransient(error) {
  const status = error && error.response && error.response.status;
  return !status || status >= 500;
}

// Checks under way in this instance, by user and token: simultaneous chats of one installation
// share one Play lookup and one slot of its daily budget.
const inFlight = new Map();

/**
 * Whether the purchase token belongs to an active Pro subscription. Any failure of the check
 * counts as not Pro (the normal cap), so a broken check can't make chats unlimited.
 */
function isPro(token, options) {
  const key = `${options.uid}:${tokenKey(token)}`;
  const running = inFlight.get(key);
  if (running) return running;
  const check = checkPro(token, options).finally(() => inFlight.delete(key));
  inFlight.set(key, check);
  return check;
}

async function checkPro(token, {db, logger, uid, now = Date.now(), fetch = fetchSubscription}) {
  const ref = db.collection(COLLECTION).doc(tokenKey(token));
  try {
    const snap = await ref.get();
    const cached = cachedPro(snap.exists ? snap.data() : undefined, now);
    if (cached !== undefined) return cached;
  } catch (e) {
    logger.warn("pro cache read failed", {error: String(e)});
  }
  const day = new Date(now).toISOString().slice(0, 10);
  try {
    if (!(await allowCheck(db, uid, day))) {
      logger.warn("pro checks used up for today", {uid});
      return false;
    }
  } catch (e) {
    logger.warn("pro check budget failed", {error: String(e)});
    return false;
  }
  let subscription;
  try {
    subscription = await fetch(token);
  } catch (e) {
    if (!isUnknownToken(e)) {
      // e.g. 401/403 while the service account has no access in the Play Console: not cached,
      // so Pro works as soon as the access is granted. Status and code only: the error message
      // can contain the request URL, and with it the purchase token.
      logger.error("pro check failed", {status: e && e.response && e.response.status, code: e && e.code});
      // a short Play outage must not use up a subscriber's lookups for the day
      if (isTransient(e)) {
        try {
          await refundCheck(db, uid, day);
        } catch (refundError) {
          logger.warn("pro check refund failed", {error: String(refundError)});
        }
      }
      return false;
    }
    subscription = undefined;
  }
  const until = proUntil(subscription, now);
  try {
    await ref.set({
      proUntil: until,
      checkedAt: now,
      state: (subscription && subscription.subscriptionState) || "UNKNOWN_TOKEN",
      testPurchase: Boolean(subscription && subscription.testPurchase),
    });
  } catch (e) {
    logger.warn("pro cache write failed", {error: String(e)});
  }
  return until > now;
}

module.exports = {
  tokenOf,
  proUntil,
  cachedPro,
  tokenKey,
  quotaKey,
  nextCheckCount,
  isUnknownToken,
  isPro,
  PRO_PRODUCTS,
};
