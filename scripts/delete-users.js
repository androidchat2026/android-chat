const admin = require('firebase-admin');

const serviceAccount = JSON.parse(process.env.FIREBASE_SERVICE_ACCOUNT_KEY || '{}');

admin.initializeApp({
  credential: admin.credential.cert(serviceAccount),
  projectId: 'android-chat-1ea9b'
});

const db = admin.firestore();

async function deleteAllUsers() {
  const snapshot = await db.collection('users').get();
  if (snapshot.empty) { console.log('No user docs found.'); process.exit(0); }
  const batch = db.batch();
  snapshot.docs.forEach(doc => {
    console.log('Deleting:', doc.id, '| username:', doc.data().username, '| email:', doc.data().email);
    batch.delete(doc.ref);
  });
  await batch.commit();
  console.log('All user docs deleted.');
  process.exit(0);
}

deleteAllUsers().catch(e => { console.error(e); process.exit(1); });
