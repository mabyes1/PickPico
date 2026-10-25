// Only a wake hint goes through Google. MCP bodies and phone credentials stay
// on the existing authenticated relay transport.
const tokenCache = new Map();
const encode = value => btoa(typeof value === "string" ? value : String.fromCharCode(...new Uint8Array(value)))
  .replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");

async function accessToken(account, fetcher) {
  const cached = tokenCache.get(account.client_email);
  if (cached && cached.until > Date.now()) return cached.token;
  const now = Math.floor(Date.now() / 1000);
  const data = `${encode(JSON.stringify({ alg: "RS256", typ: "JWT" }))}.${encode(JSON.stringify({
    iss: account.client_email, scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token", iat: now, exp: now + 3600,
  }))}`;
  const pem = account.private_key.replace(/-----[^-]+-----/g, "").replace(/\s/g, "");
  const key = await crypto.subtle.importKey("pkcs8", Uint8Array.from(atob(pem), c => c.charCodeAt(0)),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(data));
  const response = await fetcher("https://oauth2.googleapis.com/token", {
    method: "POST", signal: AbortSignal.timeout(5000),
    body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: `${data}.${encode(signature)}` }),
  });
  if (!response.ok) throw new Error(`push_auth_${response.status}`);
  const result = await response.json();
  if (!result.access_token) throw new Error("push_auth_token_missing");
  tokenCache.set(account.client_email, { token: result.access_token, until: Date.now() + 50 * 60_000 });
  return result.access_token;
}

export function wakeMessage(token, wakeId) {
  return { message: { token, android: { priority: "HIGH", ttl: "30s", collapse_key: "pickpico-wake" },
    data: { type: "relay_wake", wakeId, sentAt: String(Date.now()) } } };
}

export async function sendWake(env, token, wakeId, fetcher = fetch) {
  if (!env.FCM_SERVICE_ACCOUNT || !token) return { sent: false, reason: "push_not_configured" };
  let stage = "configuration";
  try {
    const account = JSON.parse(env.FCM_SERVICE_ACCOUNT.replace(/^\uFEFF/, "").trim());
    stage = "authorization";
    const bearer = await accessToken(account, fetcher);
    stage = "delivery";
    const response = await fetcher(`https://fcm.googleapis.com/v1/projects/${encodeURIComponent(account.project_id)}/messages:send`, {
      method: "POST", signal: AbortSignal.timeout(5000),
      headers: { Authorization: `Bearer ${bearer}`, "Content-Type": "application/json" },
      body: JSON.stringify(wakeMessage(token, wakeId)),
    });
    const result = await response.json();
    const unregistered = result.error?.details?.some(d => d.errorCode === "UNREGISTERED") || false;
    return { sent: response.ok, reason: response.ok ? "accepted" : `push_http_${response.status}`, unregistered };
  } catch (error) {
    return { sent: false, reason: error.message?.startsWith("push_auth_") ? error.message : `push_${stage}_${error.name || "Error"}`,
      ...(stage === "configuration" ? { configurationType: typeof env.FCM_SERVICE_ACCOUNT,
        firstCharacter: env.FCM_SERVICE_ACCOUNT?.charCodeAt?.(0) } : {}) };
  }
}
