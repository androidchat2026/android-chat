/**
 * FCM push relay — Cloudflare Worker (free plan, 100k requests/day).
 *
 * Why this exists: only a trusted server may ask Google (FCM) to deliver a push
 * notification. That authority is a service-account key which must never ship
 * inside the APK. This Worker holds the key as a secret and exposes ONE endpoint:
 *
 *   POST /notify
 *   Authorization: Bearer <Firebase ID token of the SENDER>
 *   { "recipientUid": "...", "senderName": "...", "preview": "..." }
 *
 * Flow: verify the sender is a real signed-in user of THIS Firebase project →
 * look up the recipient's FCM token in Firestore (users/{uid}/private/fcm,
 * readable only via admin credentials) → send the push via FCM HTTP v1.
 *
 * Secrets (set with `wrangler secret put`):
 *   SERVICE_ACCOUNT_JSON — full JSON of a Firebase service-account key with
 *                          roles: Firebase Cloud Messaging API Admin + Firestore read.
 * Vars (wrangler.toml):
 *   PROJECT_ID — the Firebase project id (android-chat-1ea9b)
 */

// ── Small in-memory caches (persist per Worker isolate, reset on redeploy) ──
let cachedAccessToken = null;      // { token, expiresAt }
let cachedGooglePublicKeys = null; // { keys, expiresAt }

export default {
  async fetch(request, env) {
    if (request.method !== 'POST' || new URL(request.url).pathname !== '/notify') {
      return json({ error: 'not found' }, 404);
    }

    // 1. Authenticate the caller: must present a valid Firebase ID token.
    const authHeader = request.headers.get('Authorization') || '';
    const idToken = authHeader.startsWith('Bearer ') ? authHeader.slice(7) : null;
    if (!idToken) return json({ error: 'missing token' }, 401);

    let senderUid;
    try {
      senderUid = await verifyFirebaseIdToken(idToken, env.PROJECT_ID);
    } catch (e) {
      return json({ error: 'invalid token' }, 401);
    }

    // 2. Validate input.
    let body;
    try { body = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
    const { recipientUid, senderName, preview } = body || {};
    if (typeof recipientUid !== 'string' || recipientUid.length === 0 || recipientUid.length > 128) {
      return json({ error: 'bad recipientUid' }, 400);
    }
    // Cap notification text so the relay can't be used to push spam walls.
    const safeName = String(senderName || 'New message').slice(0, 60);
    const safePreview = String(preview || 'You have a new message').slice(0, 120);

    // 3. Service-account access token (cached ~55 min).
    const accessToken = await getAccessToken(env);

    // 4. Recipient's FCM device token from Firestore (admin read — the doc is
    //    not readable by other users through security rules).
    const docUrl = `https://firestore.googleapis.com/v1/projects/${env.PROJECT_ID}` +
      `/databases/(default)/documents/users/${encodeURIComponent(recipientUid)}/private/fcm`;
    const docRes = await fetch(docUrl, { headers: { Authorization: `Bearer ${accessToken}` } });
    if (!docRes.ok) return json({ ok: false, reason: 'no device token' }, 200);
    const doc = await docRes.json();
    const fcmToken = doc?.fields?.token?.stringValue;
    if (!fcmToken) return json({ ok: false, reason: 'no device token' }, 200);

    // 5. Send the push (data-only: the app builds the notification, which lets it
    //    respect per-conversation mute and the "currently open chat" rule).
    const fcmRes = await fetch(
      `https://fcm.googleapis.com/v1/projects/${env.PROJECT_ID}/messages:send`,
      {
        method: 'POST',
        headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({
          message: {
            token: fcmToken,
            android: { priority: 'HIGH' },
            data: { senderUid, senderName: safeName, preview: safePreview },
          },
        }),
      }
    );
    if (!fcmRes.ok) {
      const detail = await fcmRes.text();
      return json({ ok: false, reason: 'fcm error', detail: detail.slice(0, 500) }, 502);
    }
    return json({ ok: true });
  },
};

// ── Firebase ID token verification (RS256 against Google's published keys) ──

async function verifyFirebaseIdToken(idToken, projectId) {
  const [h, p, s] = idToken.split('.');
  if (!h || !p || !s) throw new Error('malformed');
  const header = JSON.parse(atobUrl(h));
  const payload = JSON.parse(atobUrl(p));

  const now = Math.floor(Date.now() / 1000);
  if (payload.exp <= now) throw new Error('expired');
  if (payload.aud !== projectId) throw new Error('wrong aud');
  if (payload.iss !== `https://securetoken.google.com/${projectId}`) throw new Error('wrong iss');
  if (!payload.sub) throw new Error('no sub');

  const jwk = await getGooglePublicKey(header.kid);
  const key = await crypto.subtle.importKey(
    'jwk', jwk, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']
  );
  const valid = await crypto.subtle.verify(
    'RSASSA-PKCS1-v1_5', key,
    b64urlToBytes(s), new TextEncoder().encode(`${h}.${p}`)
  );
  if (!valid) throw new Error('bad signature');
  return payload.sub; // the sender's uid
}

async function getGooglePublicKey(kid) {
  if (!cachedGooglePublicKeys || cachedGooglePublicKeys.expiresAt < Date.now()) {
    const res = await fetch(
      'https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com'
    );
    const { keys } = await res.json();
    // Respect Google's cache header conservatively: 1 hour.
    cachedGooglePublicKeys = { keys, expiresAt: Date.now() + 60 * 60 * 1000 };
  }
  const jwk = cachedGooglePublicKeys.keys.find((k) => k.kid === kid);
  if (!jwk) throw new Error('unknown kid');
  return jwk;
}

// ── Service-account OAuth (JWT grant, signed with WebCrypto) ──

async function getAccessToken(env) {
  if (cachedAccessToken && cachedAccessToken.expiresAt > Date.now()) {
    return cachedAccessToken.token;
  }
  const sa = JSON.parse(env.SERVICE_ACCOUNT_JSON);
  const now = Math.floor(Date.now() / 1000);
  const claims = {
    iss: sa.client_email,
    scope: 'https://www.googleapis.com/auth/datastore https://www.googleapis.com/auth/firebase.messaging',
    aud: 'https://oauth2.googleapis.com/token',
    iat: now,
    exp: now + 3600,
  };
  const header = { alg: 'RS256', typ: 'JWT' };
  const unsigned = `${b64urlEncode(JSON.stringify(header))}.${b64urlEncode(JSON.stringify(claims))}`;

  const keyData = pemToArrayBuffer(sa.private_key);
  const key = await crypto.subtle.importKey(
    'pkcs8', keyData, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']
  );
  const signature = await crypto.subtle.sign(
    'RSASSA-PKCS1-v1_5', key, new TextEncoder().encode(unsigned)
  );
  const jwt = `${unsigned}.${bytesToB64url(new Uint8Array(signature))}`;

  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: `grant_type=${encodeURIComponent('urn:ietf:params:oauth:grant-type:jwt-bearer')}&assertion=${jwt}`,
  });
  if (!res.ok) throw new Error(`oauth failed: ${await res.text()}`);
  const data = await res.json();
  cachedAccessToken = { token: data.access_token, expiresAt: Date.now() + 55 * 60 * 1000 };
  return data.access_token;
}

// ── Encoding helpers ──

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function atobUrl(b64url) {
  return atob(b64url.replace(/-/g, '+').replace(/_/g, '/'));
}

function b64urlToBytes(b64url) {
  const bin = atobUrl(b64url);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return bytes;
}

function b64urlEncode(str) {
  return btoa(str).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function bytesToB64url(bytes) {
  let bin = '';
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function pemToArrayBuffer(pem) {
  const b64 = pem.replace(/-----[^-]+-----/g, '').replace(/\s/g, '');
  return b64urlToBytes(b64.replace(/\+/g, '-').replace(/\//g, '_')).buffer;
}
