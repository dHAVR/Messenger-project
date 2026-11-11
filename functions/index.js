"use strict";

const { initializeApp } = require("firebase-admin/app");
const { getFirestore, Timestamp } = require("firebase-admin/firestore");
const { onDocumentWritten } = require("firebase-functions/v2/firestore");
const { onSchedule } = require("firebase-functions/v2/scheduler");
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { GoogleAuth } = require("google-auth-library");
const crypto = require("node:crypto");

initializeApp();
const db = getFirestore();

async function deletePackets(chatId, sessionId) {
  const admissions = await db.collection("LiveSessions").doc(chatId).collection("admissions")
    .where("sessionId", "==", sessionId).get();
  for (const doc of admissions.docs) {
    await db.runTransaction(async (tx) => {
      const current = await tx.get(doc.ref);
      if (current.get("sessionId") === sessionId) tx.delete(doc.ref);
    });
  }
  const collection = db.collection("LiveSessions").doc(chatId).collection("packets");
  while (true) {
    const page = await collection.where("sessionId", "==", sessionId).limit(400).get();
    if (page.empty) return;
    const batch = db.batch();
    page.docs.forEach((doc) => batch.delete(doc.ref));
    await batch.commit();
  }
}

async function removeSession(chatId, sessionId) {
  const ref = db.collection("LiveSessions").doc(chatId);
  const mayDeletePackets = await db.runTransaction(async (tx) => {
    const snapshot = await tx.get(ref);
    const data = snapshot.data();
    if (data && data.sessionId === sessionId &&
        (data.status === "closed" || data.expiresAt.toMillis() <= Date.now())) {
      tx.delete(ref);
      return true;
    }
    return !data || data.sessionId !== sessionId;
  });
  if (mayDeletePackets) {
    await deletePackets(chatId, sessionId);
    await deleteIntegrityChallenges(sessionId);
  }
}

async function deleteIntegrityChallenges(sessionId) {
  while (true) {
    const page = await db.collection("SessionIntegrityChallenges")
      .where("sessionId", "==", sessionId)
      .limit(400)
      .get();
    if (page.empty) return;
    const batch = db.batch();
    page.docs.forEach((doc) => batch.delete(doc.ref));
    await batch.commit();
  }
}

function verifiedUid(request) {
  const uid = request.auth?.uid;
  if (!uid || request.auth.token.email_verified !== true) {
    throw new HttpsError("unauthenticated", "Sign in with a verified account first.");
  }
  return uid;
}

function validateSessionIds(chatId, sessionId) {
  if (typeof chatId !== "string" || chatId.length === 0 || chatId.length > 128 || chatId.includes("/")) {
    throw new HttpsError("invalid-argument", "Invalid chat identifier.");
  }
  if (typeof sessionId !== "string" ||
      !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(sessionId)) {
    throw new HttpsError("invalid-argument", "Invalid session identifier.");
  }
}

function sessionChallengeRef(challengeId) {
  return db.collection("SessionIntegrityChallenges").doc(challengeId);
}

async function verifySessionMembership(tx, uid, chatId, sessionId) {
  const sessionRef = db.collection("LiveSessions").doc(chatId);
  const chatRef = db.collection("Chats").doc(chatId);
  const sessionSnapshot = await tx.get(sessionRef);
  const chatSnapshot = await tx.get(chatRef);
  const session = sessionSnapshot.data();
  const chat = chatSnapshot.data();
  const expiresAt = session?.expiresAt?.toMillis?.() ?? 0;
  const participant = session && (session.initiatorId === uid || session.responderId === uid);
  const chatMember = chat && (chat.member1UId === uid || chat.member2UId === uid);
  if (!sessionSnapshot.exists || !chatSnapshot.exists || !participant || !chatMember ||
      session.sessionId !== sessionId || session.chatId !== chatId ||
      !["pending", "negotiating"].includes(session.status) || expiresAt <= Date.now()) {
    throw new HttpsError("failed-precondition", "The temporary session is not active.");
  }
}

function requestHash(challenge, chatId, sessionId, uid) {
  return crypto.createHash("sha256")
    .update(`${challenge}\n${chatId}\n${sessionId}\n${uid}`, "utf8")
    .digest("base64url");
}

exports.createSessionIntegrityChallenge = onCall(
  { timeoutSeconds: 20, maxInstances: 20 },
  async (request) => {
    const uid = verifiedUid(request);
    const { chatId, sessionId } = request.data || {};
    validateSessionIds(chatId, sessionId);

    const challenge = crypto.randomBytes(32).toString("base64url");
    const challengeId = crypto.randomUUID();
    const digest = crypto.createHash("sha256").update(challenge, "utf8").digest("hex");
    const boundRequestHash = requestHash(challenge, chatId, sessionId, uid);
    const ref = sessionChallengeRef(challengeId);
    await db.runTransaction(async (tx) => {
      await verifySessionMembership(tx, uid, chatId, sessionId);
      tx.create(ref, {
        uid,
        chatId,
        sessionId,
        challengeDigest: digest,
        requestHash: boundRequestHash,
        expiresAt: Timestamp.fromMillis(Date.now() + 2 * 60_000),
      });
    });
    return { challengeId, challenge, requestHash: boundRequestHash };
  },
);

async function decodePlayIntegrityToken(integrityToken) {
  const auth = new GoogleAuth({ scopes: ["https://www.googleapis.com/auth/playintegrity"] });
  const client = await auth.getClient();
  const accessTokenResult = await client.getAccessToken();
  const accessToken = typeof accessTokenResult === "string" ? accessTokenResult : accessTokenResult?.token;
  if (!accessToken) throw new Error("Could not obtain a Play Integrity API access token.");

  const response = await fetch(
    "https://playintegrity.googleapis.com/v1/com.dar_hav_projects.messenger:decodeIntegrityToken",
    {
      method: "POST",
      headers: {
        Authorization: `Bearer ${accessToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ integrity_token: integrityToken }),
      signal: AbortSignal.timeout(10_000),
    },
  );
  if (!response.ok) {
    const error = new Error(`Play Integrity token decode failed with HTTP ${response.status}.`);
    error.httpStatus = response.status;
    throw error;
  }
  const decoded = await response.json();
  return decoded.tokenPayloadExternal;
}

function rejectedIntegrityProof() {
  return new HttpsError(
    "permission-denied",
    "The Play Integrity proof did not match this session.",
    { integrityRejected: true },
  );
}

exports.verifySessionIntegrity = onCall(
  { timeoutSeconds: 30, maxInstances: 20 },
  async (request) => {
    const uid = verifiedUid(request);
    const { chatId, sessionId, challengeId, challenge, integrityToken } = request.data || {};
    validateSessionIds(chatId, sessionId);
    if (typeof challengeId !== "string" ||
        !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(challengeId) ||
        typeof challenge !== "string" || challenge.length < 40 || challenge.length > 128 ||
        typeof integrityToken !== "string" || integrityToken.length === 0 || integrityToken.length > 30_000) {
      throw new HttpsError("invalid-argument", "Invalid integrity request.");
    }

    const ref = sessionChallengeRef(challengeId);
    const suppliedDigest = crypto.createHash("sha256").update(challenge, "utf8").digest("hex");
    let expectedHash;
    await db.runTransaction(async (tx) => {
      await verifySessionMembership(tx, uid, chatId, sessionId);
      const snapshot = await tx.get(ref);
      const challengeData = snapshot.data();
      if (!snapshot.exists || challengeData.uid !== uid || challengeData.chatId !== chatId ||
          challengeData.sessionId !== sessionId || challengeData.expiresAt.toMillis() <= Date.now()) {
        throw rejectedIntegrityProof();
      }
      const storedDigest = Buffer.from(challengeData.challengeDigest, "hex");
      const givenDigest = Buffer.from(suppliedDigest, "hex");
      const digestMatches = storedDigest.length === givenDigest.length &&
        crypto.timingSafeEqual(storedDigest, givenDigest);
      if (!digestMatches || challengeData.requestHash !== requestHash(challenge, chatId, sessionId, uid)) {
        throw rejectedIntegrityProof();
      }
      expectedHash = challengeData.requestHash;
      tx.delete(ref);
    });

    let payload;
    try {
      payload = await decodePlayIntegrityToken(integrityToken);
    } catch (error) {
      if (error.httpStatus === 400) throw rejectedIntegrityProof();
      throw new HttpsError("unavailable", "Play Integrity verification is temporarily unavailable.");
    }
    const details = payload?.requestDetails;
    const issuedAt = Number(details?.timestampMillis);
    const age = Date.now() - issuedAt;
    if (details?.requestPackageName !== "com.dar_hav_projects.messenger" ||
        details?.requestHash !== expectedHash || !Number.isFinite(issuedAt) || age < -30_000 || age > 120_000) {
      throw rejectedIntegrityProof();
    }

    const appIntegrity = payload?.appIntegrity;
    const appRecognition = appIntegrity?.appRecognitionVerdict;
    const appStatus = appRecognition === "UNRECOGNIZED_VERSION" ||
      (typeof appIntegrity?.packageName === "string" &&
        appIntegrity.packageName !== "com.dar_hav_projects.messenger")
      ? "fail"
      : appRecognition === "PLAY_RECOGNIZED" &&
        appIntegrity.packageName === "com.dar_hav_projects.messenger" ? "pass" : "unknown";
    const deviceVerdicts = payload?.deviceIntegrity?.deviceRecognitionVerdict;
    const deviceStatus = Array.isArray(deviceVerdicts) &&
      (deviceVerdicts.includes("MEETS_DEVICE_INTEGRITY") || deviceVerdicts.includes("MEETS_STRONG_INTEGRITY"))
      ? "pass" : "fail";
    const appAccessRisk = payload?.environmentDetails?.appAccessRiskVerdict?.appsDetected;
    const accessRiskEvaluated = Array.isArray(appAccessRisk) && !appAccessRisk.includes("UNEVALUATED");
    const captureStatus = !accessRiskEvaluated ? "unknown" :
      appAccessRisk.some((label) => label.endsWith("_CAPTURING") || label.endsWith("_CONTROLLING"))
        ? "fail" : "pass";
    const overlayStatus = !accessRiskEvaluated ? "unknown" :
      appAccessRisk.some((label) => label.endsWith("_OVERLAYS")) ? "fail" : "pass";
     await db.runTransaction(async (tx) => {
      await verifySessionMembership(tx, uid, chatId, sessionId);
      const sessionRef = db.collection("LiveSessions").doc(chatId);
      const session = (await tx.get(sessionRef)).data();
      const admission = sessionRef.collection("admissions").doc(uid);
      if (appStatus === "pass") {
        tx.set(admission, { sessionId, uid, expiresAt: session.expiresAt });
      } else {
        tx.delete(admission);
      }
    });
    return { appStatus, deviceStatus, captureStatus, overlayStatus };
  },
);

exports.cleanupClosedSession = onDocumentWritten(
  { document: "LiveSessions/{chatId}", retry: true, timeoutSeconds: 120 },
  async (event) => {
    if (!event.data) return;
    const before = event.data.before.data();
    const after = event.data.after.data();
    if (before && (!after || before.sessionId !== after.sessionId)) {
      await deletePackets(event.params.chatId, before.sessionId);
      await deleteIntegrityChallenges(before.sessionId);
    }
    if (after && after.status === "closed") {
      await removeSession(event.params.chatId, after.sessionId);
    }
  },
);

exports.cleanupExpiredSessions = onSchedule(
  { schedule: "every 1 minutes", timeoutSeconds: 120, retryCount: 3 },
  async () => {
    const expired = await db.collection("LiveSessions")
      .where("expiresAt", "<=", Timestamp.now()).limit(200).get();
    for (const doc of expired.docs) {
      await removeSession(doc.id, doc.get("sessionId"));
    }
  },
);
