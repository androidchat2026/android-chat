# FCM Push Relay (Cloudflare Worker)

Replaces the battery-hungry 24/7 `MessageListenerService` with real push
notifications (like WhatsApp): the app sleeps, Google wakes the phone when a
message arrives. Everything here is **free**: FCM is unlimited at no cost, and
the Cloudflare Workers free plan includes 100,000 requests/day — enough for
~50,000 messages/day.

## One-time setup (~15 minutes, done by a human)

1. **Create a Cloudflare account** (free, no credit card) at
   https://dash.cloudflare.com/sign-up using `androidchat2026@gmail.com`.

2. **Get a Firebase service-account key**:
   Firebase console → Project settings → Service accounts →
   *Generate new private key*. This downloads a JSON file. Treat it like a
   password — never commit it to git.

3. **Deploy the worker** (from this `worker/` folder):
   ```
   npx wrangler login
   npx wrangler secret put SERVICE_ACCOUNT_JSON   # paste the JSON file's content
   npx wrangler deploy
   ```
   The deploy prints your relay URL, e.g.
   `https://androidchat-fcm-relay.<your-subdomain>.workers.dev`.

4. **Tell Claude the URL** — the app-side wiring (store each device's FCM token
   privately, call the relay after each send, retire the foreground service)
   is a separate code change that should only ship once this relay is live.

## What the worker does

```
sender's app ──(message sent + sender's login proof)──▶ this worker
this worker ──(verifies the sender, looks up recipient's device)──▶ Google FCM
Google FCM ──(rings the doorbell)──▶ recipient's phone wakes, shows notification
```

Security properties:
- Only signed-in users of THIS Firebase project can trigger a push
  (the worker verifies the sender's Firebase ID token cryptographically).
- Device tokens live in `users/{uid}/private/fcm`, which no other user can
  read — the worker reads them with admin credentials.
- Notification text is length-capped; message *content* never goes through
  the relay in DMs (the push says who sent it; the app fetches the real
  message from Firestore as it does today).
