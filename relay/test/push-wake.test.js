import assert from "node:assert/strict";
import test from "node:test";
import { generateKeyPairSync, verify } from "node:crypto";
import { sendWake, wakeMessage } from "../src/push-wake.js";

test("wake hint contains no MCP action, uses high priority and expires quickly", () => {
  const body = wakeMessage("device-token", "wake-123");
  assert.deepEqual(Object.keys(body.message.data).sort(), ["sentAt", "type", "wakeId"]);
  assert.equal(body.message.android.priority, "HIGH");
  assert.equal(body.message.android.ttl, "30s");
});

test("no configuration cannot send a push", async () => {
  assert.equal((await sendWake({}, "token", "wake", () => { throw Error("must not call"); })).sent, false);
});

test("FCM signs short lived OAuth assertions and identifies expired registrations", async () => {
  const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const env = { FCM_SERVICE_ACCOUNT: "\uFEFF" + JSON.stringify({ client_email: "sender@example.test", project_id: "test-project",
    private_key: privateKey.export({ type: "pkcs8", format: "pem" }) }) };
  let count = 0;
  const fetcher = async (url, options) => {
    count++;
    if (url === "https://oauth2.googleapis.com/token") {
      const jwt = options.body.get("assertion");
      const [header, claims, signature] = jwt.split(".");
      assert.ok(verify("RSA-SHA256", Buffer.from(`${header}.${claims}`), publicKey, Buffer.from(signature, "base64url")));
      const payload = JSON.parse(Buffer.from(claims, "base64url"));
      assert.equal(payload.exp - payload.iat, 3600);
      assert.equal(payload.scope, "https://www.googleapis.com/auth/firebase.messaging");
      return Response.json({ access_token: "test-bearer" });
    }
    assert.equal(url, "https://fcm.googleapis.com/v1/projects/test-project/messages:send");
    assert.equal(options.headers.Authorization, "Bearer test-bearer");
    return Response.json({ error: { details: [{ errorCode: "UNREGISTERED" }] } }, { status: 404 });
  };
  const result = await sendWake(env, "phone-token", "wake-123", fetcher);
  assert.equal(count, 2);
  assert.equal(result.unregistered, true);
  assert.equal(result.sent, false);
});
