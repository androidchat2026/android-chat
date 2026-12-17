/**
 * Firebase daily cleanup script.
 *
 * Triggered by the GitHub Actions cron job (firebase-cleanup.yml).
 *
 * What it cleans:
 *   1. Consumed message docs (consumed=true, consumedAt older than 24h)
 *   2. Stale undelivered message docs (consumed=false, timestamp older than 48h)
 *   3. Firebase Storage voice_notes/ blobs older than 24h (safety net)
 *
 * Set these GitHub secrets before enabling:
 *   FIREBASE_PROJECT_ID          — your Firebase project ID
 *   FIREBASE_SERVICE_ACCOUNT_KEY — JSON content of a service account key with
 *                                  roles/datastore.user and roles/storage.objectAdmin
 */

/**
 * NOTE: Firebase Storage is NOT used (Spark free plan).
 * Voice notes are base64-encoded in Firestore documents and cleared (set to null)
 * immediately after the recipient decodes them. The Storage cleanup section below
 * is a no-op but kept in case the project is later upgraded to Blaze.
 */
// firebase-admin v13+ removed the old admin.credential / admin.firestore() API — use the modular entry points.
const { initializeApp, cert } = require('firebase-admin/app');
const { getFirestore, FieldValue } = require('firebase-admin/firestore');
const { getStorage } = require('firebase-admin/storage');
const crypto = require('crypto');

const projectId = process.env.FIREBASE_PROJECT_ID;
const serviceAccountKey = process.env.FIREBASE_SERVICE_ACCOUNT_KEY;

if (!projectId || !serviceAccountKey) {
  console.error('Missing required environment variables: FIREBASE_PROJECT_ID, FIREBASE_SERVICE_ACCOUNT_KEY');
  process.exit(1);
}

initializeApp({
  credential: cert(JSON.parse(serviceAccountKey)),
  storageBucket: `${projectId}.appspot.com`,
});

const db = getFirestore();
const bucket = getStorage().bucket();

const NOW = Date.now();
const TWENTY_FOUR_HOURS = 24 * 60 * 60 * 1000;
const FORTY_EIGHT_HOURS = 48 * 60 * 60 * 1000;

async function deleteInBatches(query) {
  let deleted = 0;
  let snapshot = await query.get();

  while (!snapshot.empty) {
    const batch = db.batch();
    snapshot.docs.forEach(doc => batch.delete(doc.ref));
    await batch.commit();
    deleted += snapshot.docs.length;
    snapshot = await query.get();
  }
  return deleted;
}

async function cleanupFirestoreMessages() {
  console.log('--- Cleaning Firestore messages ---');

  // 1. Delete consumed messages older than 24 hours
  const consumedCutoff = NOW - TWENTY_FOUR_HOURS;
  const consumedQuery = db.collection('messages')
    .where('consumed', '==', true)
    .where('consumedAt', '<', consumedCutoff)
    .limit(500);
  const consumedDeleted = await deleteInBatches(consumedQuery);
  console.log(`Deleted ${consumedDeleted} consumed message docs`);

  // 2. Delete stale undelivered messages older than 48 hours
  const staleCutoff = NOW - FORTY_EIGHT_HOURS;
  const staleQuery = db.collection('messages')
    .where('consumed', '==', false)
    .where('timestamp', '<', staleCutoff)
    .limit(500);
  const staleDeleted = await deleteInBatches(staleQuery);
  console.log(`Deleted ${staleDeleted} stale undelivered message docs`);

  return consumedDeleted + staleDeleted;
}

async function cleanupGroupMessages() {
  console.log('--- Cleaning group messages ---');

  // listDocuments() includes "virtual" parents that only exist because they
  // have a messages subcollection — exactly what we need to find orphans.
  const groupRefs = await db.collection('groupMessages').listDocuments();
  let orphanedDeleted = 0;
  let oldDeleted = 0;

  for (const groupRef of groupRefs) {
    const groupId = groupRef.id;
    const groupSnap = await db.collection('groups').doc(groupId).get();
    const messagesQuery = db.collection('groupMessages').doc(groupId)
      .collection('messages').limit(500);

    if (!groupSnap.exists) {
      // Group was deleted — purge its entire message history
      const n = await deleteInBatches(messagesQuery);
      orphanedDeleted += n;
      if (n > 0) console.log(`  Purged ${n} messages of deleted group ${groupId}`);
    } else {
      // Group alive — delete messages older than 8 days. Clients only ever
      // sync the last 7 days, so nothing newer than that window is lost.
      const cutoff = NOW - 8 * 24 * 60 * 60 * 1000;
      const oldQuery = db.collection('groupMessages').doc(groupId)
        .collection('messages').where('timestamp', '<', cutoff).limit(500);
      oldDeleted += await deleteInBatches(oldQuery);
    }
  }

  console.log(`Deleted ${orphanedDeleted} orphaned + ${oldDeleted} expired group message docs`);
  return orphanedDeleted + oldDeleted;
}

/**
 * Privacy backfill for user documents — PHASE 1 (additive) by default.
 *
 * The users collection is readable by every signed-in user (needed for search and the
 * People list), so it should not carry private data. Older accounts still store a
 * plaintext `email` and an `fcmToken`.
 *
 * This runs in two phases because the app is LIVE and older installs are still out
 * there:
 *
 *   Phase 1 (default): add `emailHash`, and remove `fcmToken` (already dead — nothing
 *     reads it in any shipped version, so dropping it breaks nothing).
 *     `email` is KEPT: app versions <= 7 still search with whereEqualTo('email', ...),
 *     and deleting it would silently break user-search for everyone who hasn't updated.
 *
 *   Phase 2: once Play shows a negligible share of installs below versionCode 8, run
 *     with REMOVE_LEGACY_EMAIL=true to strip the plaintext addresses. v1.6+ searches by
 *     emailHash, so those clients are unaffected.
 *
 * Safe to run repeatedly.
 */
const REMOVE_LEGACY_EMAIL = process.env.REMOVE_LEGACY_EMAIL === 'true';

async function backfillUserPrivacy() {
  console.log(`--- Backfilling user privacy fields (phase ${REMOVE_LEGACY_EMAIL ? 2 : 1}) ---`);

  const users = await db.collection('users').get();
  let updated = 0;

  for (const doc of users.docs) {
    const data = doc.data();
    const hasLegacyEmail = typeof data.email === 'string';
    const hasToken = data.fcmToken !== undefined;
    const needsHash = hasLegacyEmail && !data.emailHash;
    const dropEmail = hasLegacyEmail && REMOVE_LEGACY_EMAIL;
    if (!needsHash && !hasToken && !dropEmail) continue;

    const patch = {};
    // Always add the hash before the address can ever be removed, so a user is never
    // unfindable in between the two phases.
    if (needsHash) {
      patch.emailHash = crypto
        .createHash('sha256')
        .update(data.email.trim().toLowerCase())
        .digest('hex');
    }
    if (hasToken) patch.fcmToken = FieldValue.delete();
    if (dropEmail) patch.email = FieldValue.delete();

    await doc.ref.update(patch);
    updated++;
  }

  console.log(
    `Backfilled ${updated} user docs (emailHash added, fcmToken removed` +
    `${REMOVE_LEGACY_EMAIL ? ', legacy email removed' : ', legacy email KEPT for old clients'})`
  );
  return updated;
}

async function cleanupStorageVoiceNotes() {
  console.log('--- Cleaning Storage voice_notes/ ---');

  const cutoffDate = new Date(NOW - TWENTY_FOUR_HOURS);
  let files;
  try {
    [files] = await bucket.getFiles({ prefix: 'voice_notes/' });
  } catch (err) {
    // Spark plan: there is no Storage bucket. Nothing to clean, so skip instead of failing the job.
    console.log(`Storage not available (${err.message}) — skipped`);
    return 0;
  }

  let deleted = 0;
  const deletePromises = files
    .filter(file => {
      const updated = new Date(file.metadata.updated);
      return updated < cutoffDate;
    })
    .map(async file => {
      try {
        await file.delete();
        deleted++;
        console.log(`  Deleted storage blob: ${file.name}`);
      } catch (err) {
        console.warn(`  Failed to delete ${file.name}: ${err.message}`);
      }
    });

  await Promise.all(deletePromises);
  console.log(`Deleted ${deleted} storage voice note blobs`);
  return deleted;
}

async function main() {
  console.log(`Firebase cleanup started at ${new Date().toISOString()}`);
  console.log(`Project: ${projectId}`);

  try {
    const firestoreDeleted = await cleanupFirestoreMessages();
    const groupDeleted = await cleanupGroupMessages();
    const usersBackfilled = await backfillUserPrivacy();
    const storageDeleted = await cleanupStorageVoiceNotes();

    console.log('\n=== Cleanup summary ===');
    console.log(`  Firestore docs deleted: ${firestoreDeleted}`);
    console.log(`  Group message docs deleted: ${groupDeleted}`);
    console.log(`  User docs privacy-backfilled: ${usersBackfilled}`);
    console.log(`  Storage blobs deleted:  ${storageDeleted}`);
    console.log(`Finished at ${new Date().toISOString()}`);
  } catch (err) {
    console.error('Cleanup failed:', err);
    process.exit(1);
  }
}

main();
