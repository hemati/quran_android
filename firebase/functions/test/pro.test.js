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
  // the subscription ran out since the check: ask again instead of trusting the old answer
  assert.equal(pro.cachedPro({proUntil: NOW - 1, checkedAt: NOW - 2 * HOUR}, NOW), undefined);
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
  const docs = new Map(stored ? [[pro.tokenKey("token"), stored]] : []);
  return {
    docs,
    collection: () => ({
      doc: (id) => ({
        get: async () => ({exists: docs.has(id), data: () => docs.get(id)}),
        set: async (data) => docs.set(id, data),
      }),
    }),
  };
}

const quietLogger = {warn: () => {}, error: () => {}};

test("a fresh stored check answers without asking Play", async () => {
  const db = fakeDb({proUntil: NOW + 24 * HOUR, checkedAt: NOW - HOUR});
  const result = await pro.isPro("token", {db, logger: quietLogger, now: NOW,
    fetch: async () => assert.fail("Play must not be asked")});
  assert.equal(result, true);
});

test("Play's answer is stored under a hash of the token", async () => {
  const db = fakeDb();
  const result = await pro.isPro("token", {db, logger: quietLogger, now: NOW,
    fetch: async () => subscription("SUBSCRIPTION_STATE_ACTIVE",
      item("qurangpt_subscription", "2027-01-13T10:00:00Z"))});
  assert.equal(result, true);
  const stored = db.docs.get(pro.tokenKey("token"));
  assert.equal(stored.checkedAt, NOW);
  assert.equal(stored.state, "SUBSCRIPTION_STATE_ACTIVE");
  assert.ok(!db.docs.has("token"), "the token itself is not a document ID");
});

test("an unknown token is not Pro and is remembered, a failing check is not remembered", async () => {
  const unknown = fakeDb();
  const notFound = Object.assign(new Error("not found"), {response: {status: 404}});
  assert.equal(await pro.isPro("token", {db: unknown, logger: quietLogger, now: NOW,
    fetch: async () => { throw notFound; }}), false);
  assert.equal(unknown.docs.get(pro.tokenKey("token")).state, "UNKNOWN_TOKEN");

  // no access in the Play Console yet: normal cap, and nothing stored that would delay Pro
  const denied = fakeDb();
  const forbidden = Object.assign(new Error("forbidden"), {response: {status: 403}});
  assert.equal(await pro.isPro("token", {db: denied, logger: quietLogger, now: NOW,
    fetch: async () => { throw forbidden; }}), false);
  assert.equal(denied.docs.size, 0);
});
