const test = require("node:test");
const assert = require("node:assert/strict");
const pro = require("../pro");

const NOW = Date.parse("2026-12-13T10:00:00Z");
const HOUR = 60 * 60 * 1000;

function subscription(state, ...items) {
  return {subscriptionState: state, lineItems: items};
}

function item(productId, expiryTime) {
  return {productId, expiryTime};
}

test("an active, a grace-period and a cancelled but paid subscription are Pro until they expire", () => {
  const expiry = "2027-01-13T10:00:00Z";
  for (const state of ["SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD",
    "SUBSCRIPTION_STATE_CANCELED"]) {
    assert.equal(pro.proUntil(subscription(state, item("qurangpt_subscription", expiry)), NOW),
      Date.parse(expiry), state);
  }
});

test("expired, paused, on-hold or pending subscriptions and other products are not Pro", () => {
  const future = "2027-01-13T10:00:00Z";
  for (const state of ["SUBSCRIPTION_STATE_EXPIRED", "SUBSCRIPTION_STATE_PAUSED",
    "SUBSCRIPTION_STATE_ON_HOLD", "SUBSCRIPTION_STATE_PENDING"]) {
    assert.equal(pro.proUntil(subscription(state, item("qurangpt_subscription", future)), NOW), 0, state);
  }
  // an active subscription of another app or product
  assert.equal(pro.proUntil(subscription("SUBSCRIPTION_STATE_ACTIVE", item("other_sub", future)), NOW), 0);
  // the line item has run out although the state still says active
  assert.equal(pro.proUntil(subscription("SUBSCRIPTION_STATE_ACTIVE",
    item("qurangpt_subscription_yearly", "2026-12-01T00:00:00Z")), NOW), 0);
  assert.equal(pro.proUntil(undefined, NOW), 0);
  assert.equal(pro.proUntil({subscriptionState: "SUBSCRIPTION_STATE_ACTIVE"}, NOW), 0);
});

test("a stored check is used while fresh, then Play is asked again", () => {
  const pro6h = {proUntil: NOW + 30 * 24 * HOUR, checkedAt: NOW - 5 * HOUR};
  assert.equal(pro.cachedPro(pro6h, NOW), true);
  assert.equal(pro.cachedPro({...pro6h, checkedAt: NOW - 7 * HOUR}, NOW), undefined);
  // the subscription ran out since the check, maybe it renewed: ask again, also within the hour
  // a negative answer would be kept
  assert.equal(pro.cachedPro({proUntil: NOW - 1, checkedAt: NOW - 2 * HOUR}, NOW), undefined);
  assert.equal(pro.cachedPro({proUntil: NOW - 1, checkedAt: NOW - 15 * 60 * 1000}, NOW), undefined);
  const notPro = {proUntil: 0, checkedAt: NOW - 30 * 60 * 1000};
  assert.equal(pro.cachedPro(notPro, NOW), false);
  assert.equal(pro.cachedPro({...notPro, checkedAt: NOW - 2 * HOUR}, NOW), undefined);
  assert.equal(pro.cachedPro(undefined, NOW), undefined);
});

test("only plausible tokens are checked", () => {
  assert.equal(pro.tokenOf("abc.def"), "abc.def");
  assert.equal(pro.tokenOf(""), null);
  assert.equal(pro.tokenOf(42), null);
  assert.equal(pro.tokenOf(undefined), null);
  assert.equal(pro.tokenOf("x".repeat(5000)), null);
});

function fakeDb(stored) {
  // collection/id -> data
  const docs = new Map(stored ? [[`qurangptPro/${pro.tokenKey("token")}`, stored]] : []);
  const docRef = (collection, id) => {
    const key = `${collection}/${id}`;
    return {
      key,
      get: async () => ({exists: docs.has(key), data: () => docs.get(key)}),
      set: async (data) => docs.set(key, data),
    };
  };
  return {
    docs,
    collection: (collection) => ({doc: (id) => docRef(collection, id)}),
    runTransaction: async (fn) => fn({
      get: (ref) => ref.get(),
      set: (ref, data) => docs.set(ref.key, data),
    }),
  };
}

const quietLogger = {warn: () => {}, error: () => {}};

test("a fresh stored check answers without asking Play", async () => {
  const db = fakeDb({proUntil: NOW + 24 * HOUR, checkedAt: NOW - HOUR});
  const result = await pro.isPro("token", {db, logger: quietLogger, uid: "u1", now: NOW,
    fetch: async () => assert.fail("Play must not be asked")});
  assert.equal(result, true);
});

test("Play's answer is stored under a hash of the token", async () => {
  const db = fakeDb();
  const result = await pro.isPro("token", {db, logger: quietLogger, uid: "u1", now: NOW,
    fetch: async () => subscription("SUBSCRIPTION_STATE_ACTIVE",
      item("qurangpt_subscription", "2027-01-13T10:00:00Z"))});
  assert.equal(result, true);
  const stored = db.docs.get(`qurangptPro/${pro.tokenKey("token")}`);
  assert.equal(stored.checkedAt, NOW);
  assert.equal(stored.state, "SUBSCRIPTION_STATE_ACTIVE");
  assert.ok(![...db.docs.keys()].some((k) => k.includes("token")), "the token itself is not a document ID");
});

test("an unknown token is not Pro and is remembered, a failing check is not remembered", async () => {
  const unknown = fakeDb();
  const notFound = Object.assign(new Error("not found"), {response: {status: 404}});
  assert.equal(await pro.isPro("token", {db: unknown, logger: quietLogger, uid: "u1", now: NOW,
    fetch: async () => { throw notFound; }}), false);
  assert.equal(unknown.docs.get(`qurangptPro/${pro.tokenKey("token")}`).state, "UNKNOWN_TOKEN");

  // no access in the Play Console yet: normal cap, and nothing stored that would delay Pro
  const denied = fakeDb();
  const forbidden = Object.assign(new Error("forbidden"), {response: {status: 403}});
  assert.equal(await pro.isPro("token", {db: denied, logger: quietLogger, uid: "u1", now: NOW,
    fetch: async () => { throw forbidden; }}), false);
  assert.ok(!denied.docs.has(`qurangptPro/${pro.tokenKey("token")}`));
});

test("a user can make only a few Play lookups a day", async () => {
  const db = fakeDb();
  let lookups = 0;
  const fetch = async () => {
    lookups++;
    throw Object.assign(new Error("not found"), {response: {status: 404}});
  };
  // a new random token each time: none has a stored answer
  for (let i = 0; i < 8; i++) {
    await pro.isPro(`token-${i}`, {db, logger: quietLogger, uid: "u1", now: NOW, fetch});
  }
  assert.equal(lookups, 5);
  // another user and the next day have their own budget
  await pro.isPro("token-x", {db, logger: quietLogger, uid: "u2", now: NOW, fetch});
  await pro.isPro("token-y", {db, logger: quietLogger, uid: "u1", now: NOW + 24 * HOUR, fetch});
  assert.equal(lookups, 7);
});

test("a subscription's own allowance is one per purchase, not per installation", () => {
  assert.equal(pro.quotaKey("token"), `pro_${pro.tokenKey("token")}`);
  assert.notEqual(pro.quotaKey("token"), pro.quotaKey("other"));
  assert.deepEqual(pro.nextCheckCount(undefined, "2026-12-13"), {day: "2026-12-13", count: 1});
  assert.equal(pro.nextCheckCount({day: "2026-12-13", count: 5}, "2026-12-13"), null);
  assert.deepEqual(pro.nextCheckCount({day: "2026-12-12", count: 5}, "2026-12-13"), {day: "2026-12-13", count: 1});
});

test("simultaneous checks of one token share one Play lookup", async () => {
  const db = fakeDb();
  let lookups = 0;
  const fetch = async () => {
    lookups++;
    await new Promise((r) => setTimeout(r, 10));
    return subscription("SUBSCRIPTION_STATE_ACTIVE", item("qurangpt_subscription", "2027-01-13T10:00:00Z"));
  };
  const options = {db, logger: quietLogger, uid: "u1", now: NOW, fetch};
  const results = await Promise.all([pro.isPro("token", options), pro.isPro("token", options),
    pro.isPro("token", options)]);
  assert.deepEqual(results, [true, true, true]);
  assert.equal(lookups, 1);
  assert.equal(db.docs.get("qurangptProChecks/u1").count, 1);
});

test("a Play outage gives the lookup back, a refused token does not", async () => {
  const db = fakeDb();
  const outage = async () => { throw Object.assign(new Error("timeout"), {code: "ETIMEDOUT"}); };
  for (let i = 0; i < 8; i++) {
    assert.equal(await pro.isPro("token", {db, logger: quietLogger, uid: "u1", now: NOW, fetch: outage}), false);
  }
  assert.equal(db.docs.get("qurangptProChecks/u1").count, 0);

  const forbidden = async () => { throw Object.assign(new Error("forbidden"), {response: {status: 403}}); };
  await pro.isPro("token", {db, logger: quietLogger, uid: "u2", now: NOW, fetch: forbidden});
  assert.equal(db.docs.get("qurangptProChecks/u2").count, 1);
});
