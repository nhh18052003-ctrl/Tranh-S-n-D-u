const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ADMIN_UID = "admin_root_001";
const ADMIN_EMAIL = "nhh18052003@gmail.com";
const DELEGATED_ADMIN_UID = "admin_sub_002";
const ARTIST_A_UID = "artist_alice_101";
const ARTIST_B_UID = "artist_bob_202";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function makeOrderPayload(overrides = {}) {
  const ts = new Date(Date.now() - 2000);
  return {
    artistId: ARTIST_A_UID,
    artistName: "Họa sĩ Alice",
    artistEmail: "alice@example.com",
    orderDate: "2026-12-12",
    deadline: "2026-12-20",
    paintingTitle: "Sơn thủy hữu tình",
    lengthCm: 100,
    widthCm: 100,
    phone: "0901234567",
    address: "Hà Nội",
    status: "Đang vẽ",
    revisionNote: "",
    paid: false,
    paidDate: "",
    paidBatchId: "",
    paidBatchLabel: "",
    createdAt: ts,
    updatedAt: ts,
    ...overrides,
  };
}

function makeArtistProfilePayload(uid, overrides = {}) {
  const ts = new Date(Date.now() - 2000);
  return {
    userId: uid,
    displayName: "Họa sĩ Alice",
    email: "alice@example.com",
    role: "artist",
    createdAt: ts,
    updatedAt: ts,
    ...overrides,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user: denied all reads and writes", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("orders").get());
  await assertFails(unauthDb.collection("users").doc(ARTIST_A_UID).get());
  await assertFails(unauthDb.collection("orders").doc("ord_001").set(makeOrderPayload()));
});

test("Artist profile: owner creates & updates own profile, blocked from self-promoting role or reading peers", async () => {
  const aliceDb = testEnv.authenticatedContext(ARTIST_A_UID, { email: "alice@example.com", email_verified: true }).firestore();
  const bobDb = testEnv.authenticatedContext(ARTIST_B_UID, { email: "bob@example.com", email_verified: true }).firestore();

  await assertSucceeds(
    aliceDb.collection("users").doc(ARTIST_A_UID).set(makeArtistProfilePayload(ARTIST_A_UID))
  );

  // Reject self-assigned admin role on create
  await assertFails(
    bobDb.collection("users").doc(ARTIST_B_UID).set(makeArtistProfilePayload(ARTIST_B_UID, { role: "admin" }))
  );

  // Owner partial update allowed
  await assertSucceeds(
    aliceDb.collection("users").doc(ARTIST_A_UID).update({
      displayName: "Alice Nguyễn",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Owner cannot tamper with role or add ghost fields
  await assertFails(
    aliceDb.collection("users").doc(ARTIST_A_UID).update({
      role: "admin",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ARTIST_A_UID).update({
      isVerified: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Cross-user PII read & collection list denied for regular artists
  await assertFails(bobDb.collection("users").doc(ARTIST_A_UID).get());
  await assertFails(bobDb.collection("users").get());
});

test("Orders: artist creates, reads, updates, deletes only own orders; cross-user & unfiltered list denied", async () => {
  const aliceDb = testEnv.authenticatedContext(ARTIST_A_UID, { email: "alice@example.com", email_verified: true }).firestore();
  const bobDb = testEnv.authenticatedContext(ARTIST_B_UID, { email: "bob@example.com", email_verified: true }).firestore();

  // Regular artist existence check before create (matches StudioRepository.upsertOrder)
  await assertSucceeds(
    aliceDb.collection("orders").doc("ord_alice_1").get()
  );

  // Valid create matching Kotlin OrderRepository payload (no `id` field)
  await assertSucceeds(
    aliceDb.collection("orders").doc("ord_alice_1").set(makeOrderPayload())
  );

  // Reject @DocumentId `id` field or ghost field in payload
  await assertFails(
    aliceDb.collection("orders").doc("ord_alice_bad").set(makeOrderPayload({ id: "ord_alice_bad" }))
  );

  // Reject future timestamp tampering
  await assertFails(
    aliceDb.collection("orders").doc("ord_alice_future").set(makeOrderPayload({ createdAt: new Date(Date.now() + 60000) }))
  );

  // Reject spoofing another artistId
  await assertFails(
    aliceDb.collection("orders").doc("ord_spoof").set(makeOrderPayload({ artistId: ARTIST_B_UID }))
  );

  // Scoped query matches Kotlin OrderRepository for artists
  await assertSucceeds(
    aliceDb.collection("orders").where("artistId", "==", ARTIST_A_UID).get()
  );

  // Unfiltered query denied for regular artist
  await assertFails(aliceDb.collection("orders").get());

  // Cross-user read/update/delete denied
  await assertFails(bobDb.collection("orders").doc("ord_alice_1").get());
  await assertFails(bobDb.collection("orders").doc("ord_alice_1").update({ status: "Hoàn thành", updatedAt: new Date(Date.now() - 500) }));
  await assertFails(bobDb.collection("orders").doc("ord_alice_1").delete());

  // Owner partial update allowed while unpaid
  await assertSucceeds(
    aliceDb.collection("orders").doc("ord_alice_1").update({
      status: "Hoàn thành",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Owner cannot mutate immutable artistId or createdAt
  await assertFails(
    aliceDb.collection("orders").doc("ord_alice_1").update({
      artistId: ARTIST_B_UID,
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    aliceDb.collection("orders").doc("ord_alice_1").update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Owner settles payout -> once paid, terminal state locks against non-admin tampering
  await assertSucceeds(
    aliceDb.collection("orders").doc("ord_alice_1").update({
      paid: true,
      paidDate: "2026-12-12",
      paidBatchId: "batch_01",
      paidBatchLabel: "Kỳ 12/2026",
      updatedAt: new Date(Date.now() - 400),
    })
  );
  await assertFails(
    aliceDb.collection("orders").doc("ord_alice_1").update({
      lengthCm: 500,
      updatedAt: new Date(Date.now() - 300),
    })
  );
  await assertFails(aliceDb.collection("orders").doc("ord_alice_1").delete());
});

test("Admin: bootstrapped verified admin & delegated admin can list/aggregate all artists and orders; unverified email spoof rejected", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(ARTIST_A_UID).set(makeArtistProfilePayload(ARTIST_A_UID));
    await db.collection("users").doc(ARTIST_B_UID).set(makeArtistProfilePayload(ARTIST_B_UID, { displayName: "Họa sĩ Bob", email: "bob@example.com" }));
    await db.collection("orders").doc("ord_a").set(makeOrderPayload({ artistId: ARTIST_A_UID }));
    await db.collection("orders").doc("ord_b").set(makeOrderPayload({ artistId: ARTIST_B_UID, artistName: "Họa sĩ Bob", artistEmail: "bob@example.com", paid: true }));
  });

  // Email spoofing attack (matching admin email but email_verified = false) MUST FAIL
  const spoofAdminDb = testEnv.authenticatedContext("spoof_uid", { email: ADMIN_EMAIL, email_verified: false }).firestore();
  await assertFails(spoofAdminDb.collection("orders").get());
  await assertFails(spoofAdminDb.collection("users").get());

  // Verified bootstrapped admin succeeds on global list & aggregation
  const adminDb = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();
  await assertSucceeds(adminDb.collection("orders").get());
  await assertSucceeds(adminDb.collection("users").get());

  // Admin can modify paid order & grant delegated admin
  await assertSucceeds(
    adminDb.collection("orders").doc("ord_b").update({
      status: "Đã giao",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertSucceeds(
    adminDb.collection("admins").doc(DELEGATED_ADMIN_UID).set({
      adminUid: DELEGATED_ADMIN_UID,
      email: "subadmin@example.com",
      displayName: "Quản lý phụ",
      grantedBy: ADMIN_UID,
      createdAt: new Date(Date.now() - 500),
    })
  );

  // Regular artist cannot grant themselves admin
  const aliceDb = testEnv.authenticatedContext(ARTIST_A_UID, { email: "alice@example.com", email_verified: true }).firestore();
  await assertFails(
    aliceDb.collection("admins").doc(ARTIST_A_UID).set({
      adminUid: ARTIST_A_UID,
      email: "alice@example.com",
      displayName: "Họa sĩ Alice",
      grantedBy: ARTIST_A_UID,
      createdAt: new Date(Date.now() - 500),
    })
  );

  // Delegated admin can now list all orders across artists
  const subAdminDb = testEnv.authenticatedContext(DELEGATED_ADMIN_UID, { email: "subadmin@example.com", email_verified: true }).firestore();
  await assertSucceeds(subAdminDb.collection("orders").get());
  await assertSucceeds(subAdminDb.collection("users").get());
});

test("Account deletion: owner deletes own profile, admin deletes artist accounts, cross-user deletion denied", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(ARTIST_A_UID).set(makeArtistProfilePayload(ARTIST_A_UID));
    await db.collection("users").doc(ARTIST_B_UID).set(makeArtistProfilePayload(ARTIST_B_UID, { displayName: "Họa sĩ Bob", email: "bob@example.com" }));
    await db.collection("admins").doc(DELEGATED_ADMIN_UID).set({
      adminUid: DELEGATED_ADMIN_UID,
      email: "subadmin@example.com",
      displayName: "Quản lý phụ",
      grantedBy: ADMIN_UID,
      createdAt: new Date(Date.now() - 1000),
    });
  });

  const aliceDb = testEnv.authenticatedContext(ARTIST_A_UID, { email: "alice@example.com", email_verified: true }).firestore();
  const bobDb = testEnv.authenticatedContext(ARTIST_B_UID, { email: "bob@example.com", email_verified: true }).firestore();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();

  // Regular artist CANNOT delete another artist's profile or admin record
  await assertFails(aliceDb.collection("users").doc(ARTIST_B_UID).delete());
  await assertFails(aliceDb.collection("admins").doc(DELEGATED_ADMIN_UID).delete());

  // Regular artist CAN delete their own profile
  await assertSucceeds(aliceDb.collection("users").doc(ARTIST_A_UID).delete());

  // Verified admin CAN delete another artist's profile & delegated admin record
  await assertSucceeds(adminDb.collection("users").doc(ARTIST_B_UID).delete());
  await assertSucceeds(adminDb.collection("admins").doc(DELEGATED_ADMIN_UID).delete());

  // Unauthenticated cannot delete
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ARTIST_A_UID).delete());
  // Bob trying to delete non-own doc still fails
  await assertFails(bobDb.collection("users").doc(ADMIN_UID).delete());
});

