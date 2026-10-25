import { DurableObject } from "cloudflare:workers";
import { deliveryAckTimeoutMs, pendingEntriesForSocket, selectHealthiestSocket } from "./socket-health.js";
import { offlineResult } from "./offline-result.js";
import { sendWake } from "./push-wake.js";
import { oauthFetch } from "./oauth.js";
import { GRANT_HEADER, grantActive, handleNodeOAuth, cleanupOAuth } from "./oauth-node.js";

// HUMAN_HELP uses a renewable human-idle lease, so its total wall-clock wait
// can legitimately exceed one 360-second lease. This is only a transport
// safety net; the product-level timeout is enforced by PickPico itself.
const REQUEST_TIMEOUT_MS = 30 * 60_000;
// Past FRESH the phone is merely late (Doze can freeze its heartbeat timer for ~1 min while the
// socket still receives). Only past STALE do we treat the node as offline. Delivery ACK is the
// end-to-end proof, so a late node gets a longer ACK window instead of an immediate refusal.
const HEARTBEAT_FRESH_MS = 35_000;
const HEARTBEAT_STALE_MS = 120_000;
const DELIVERY_ACK_TIMEOUT_MS = 5_000;
const LATE_NODE_DELIVERY_ACK_TIMEOUT_MS = 20_000;
const NODE_ID_PATTERN = /^[A-Za-z0-9_-]{16,128}$/;

const relay = {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health") {
      return json({ ok: true, service: "pickpico-relay" });
    }

    if (url.pathname === "/u.apk") {
      if (request.method !== "GET") {
        return json({ error: "method_not_allowed" }, 405, { Allow: "GET" });
      }
      const latestText = await env.UPDATE_KV.get("latest.json");
      if (!latestText) {
        return json({ error: "update_not_published" }, 404);
      }
      let latest;
      try {
        latest = JSON.parse(latestText);
      } catch (_) {
        return json({ error: "update_manifest_invalid" }, 500);
      }
      const apkUrl = typeof latest.apkUrl === "string" ? latest.apkUrl : "";
      if (!apkUrl.startsWith("https://") && !apkUrl.startsWith("http://")) {
        return json({ error: "update_manifest_invalid" }, 500);
      }
      return Response.redirect(apkUrl, 302);
    }

    if (url.pathname === "/v1/update/latest") {
      if (request.method !== "GET") {
        return json({ error: "method_not_allowed" }, 405, { Allow: "GET" });
      }
      const latest = await env.UPDATE_KV.get("latest.json");
      if (!latest) {
        return json({ error: "update_not_published" }, 404);
      }
      return new Response(latest, {
        headers: {
          "content-type": "application/json; charset=utf-8",
          "cache-control": "no-store",
        },
      });
    }

    const updateFileMatch = url.pathname.match(/^\/v1\/update\/files\/(.+)$/);
    if (updateFileMatch) {
      if (request.method !== "GET") {
        return json({ error: "method_not_allowed" }, 405, { Allow: "GET" });
      }
      const key = decodeURIComponent(updateFileMatch[1]);
      if (!/^releases\/[A-Za-z0-9._-]+\.apk$/.test(key)) {
        return json({ error: "invalid_update_file" }, 400);
      }
      const metadataText = await env.UPDATE_KV.get(`${key}:meta`);
      if (!metadataText) {
        return json({ error: "update_file_not_found" }, 404);
      }
      let metadata;
      try {
        metadata = JSON.parse(metadataText);
      } catch (_) {
        return json({ error: "update_file_metadata_invalid" }, 500);
      }
      const chunkCount = Number(metadata.chunkCount);
      const totalBytes = Number(metadata.totalBytes);
      if (!Number.isInteger(chunkCount) || chunkCount < 1 || chunkCount > 64
          || !Number.isSafeInteger(totalBytes) || totalBytes < 1) {
        return json({ error: "update_file_metadata_invalid" }, 500);
      }

      const body = new ReadableStream({
        async start(controller) {
          try {
            for (let index = 0; index < chunkCount; index += 1) {
              const chunkKey = `${key}:chunk:${String(index).padStart(3, "0")}`;
              const chunk = await env.UPDATE_KV.get(chunkKey, "arrayBuffer");
              if (!chunk) {
                throw new Error(`missing chunk ${index}`);
              }
              controller.enqueue(new Uint8Array(chunk));
            }
            controller.close();
          } catch (error) {
            controller.error(error);
          }
        },
      });

      return new Response(body, {
        headers: {
          "content-type": "application/vnd.android.package-archive",
          "content-length": String(totalBytes),
          "cache-control": "public, max-age=31536000, immutable",
          "etag": `"${metadata.sha256 || key}"`,
        },
      });
    }

    // v1/v2 remain available for existing clients. v3/v4 are Thin MCP public-schema
    // boundaries; v4 forces clients to refresh schema after PicoADB was added.
    const match = url.pathname.match(/^\/(v1|v2|v3|v4)\/nodes\/([^/]+)\/(connect|mcp|status)$/);
    if (!match) {
      return json({ error: "not_found" }, 404);
    }

    const apiVersion = match[1];
    const nodeId = match[2];
    const action = match[3];
    if ((apiVersion === "v2" || apiVersion === "v3" || apiVersion === "v4") && action !== "mcp") {
      return json({ error: "not_found" }, 404);
    }
    if (!NODE_ID_PATTERN.test(nodeId)) {
      return json({ error: "invalid_node_id" }, 400);
    }

    const stub = env.NODE_RELAY.get(env.NODE_RELAY.idFromName(nodeId));
    return stub.fetch(request);
  },
};

export default {
  async fetch(request, env, ctx) {
    const authenticated = await oauthFetch(request, env, ctx, (verified, bindings) => relay.fetch(verified, bindings));
    return authenticated || relay.fetch(request, env);
  },
};

export class NodeRelay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.ctx = ctx;
    this.env = env;
    this.pending = new Map();
    this.wakeInFlight = null;
    this.readyWaiters = new Set();
  }

  async fetch(request) {
    const url = new URL(request.url);
    const ownerAuth = await handleNodeOAuth(this, request);
    if (ownerAuth) return ownerAuth;
    if (url.pathname.endsWith("/connect")) {
      return this.connectNode(request);
    }
    if ((url.pathname.endsWith("/status") || url.pathname.endsWith("/mcp"))
        && request.method !== "OPTIONS"
        && !await grantActive(this, request.headers.get(GRANT_HEADER))) {
      return json({ error: "oauth_required" }, 401, { "Cache-Control": "no-store" });
    }
    if (url.pathname.endsWith("/status")) {
      const sockets = this.nodeSockets();
      const healthySockets = sockets.filter((socket) => this.isSocketHealthy(socket));
      const heartbeatAges = sockets
        .map((socket) => this.socketHeartbeatAgeMs(socket))
        .filter((value) => Number.isFinite(value));
      const freshestSocket = selectHealthiestSocket(
        sockets,
        (candidate) => this.socketHeartbeatAgeMs(candidate),
        Number.MAX_SAFE_INTEGER,
      );
      const activeAttachment = freshestSocket?.deserializeAttachment?.() || {};
      const lastDisconnect = await this.ctx.storage.get("lastDisconnect") || {};
      const activeHeartbeatAt = Number(activeAttachment.lastHeartbeatAt);
      const lastHeartbeatAt = Number.isFinite(activeHeartbeatAt) && activeHeartbeatAt > 0
        ? activeHeartbeatAt
        : Number(lastDisconnect.lastHeartbeatAt) || null;
      return json({
        online: healthySockets.length > 0,
        connectedSockets: sockets.length,
        healthySockets: healthySockets.length,
        lastHeartbeatAgeMs: heartbeatAges.length ? Math.min(...heartbeatAges) : null,
        lastNodeSeenAt: lastHeartbeatAt ? new Date(lastHeartbeatAt).toISOString() : null,
        lastHeartbeatAt: lastHeartbeatAt ? new Date(lastHeartbeatAt).toISOString() : null,
        connectionId: activeAttachment.connectionId || lastDisconnect.connectionId || null,
        connectedAt: activeAttachment.connectedAt || lastDisconnect.connectedAt || null,
        lastDisconnectAt: lastDisconnect.disconnectedAt || null,
        disconnectReason: lastDisconnect.reason || null,
        pendingRequests: this.pending.size,
        push: await this.ctx.storage.get("pushStatus") || { configured: false },
      });
    }
    if (url.pathname.endsWith("/mcp")) {
      if (request.method === "OPTIONS") {
        return new Response(null, { status: 204, headers: corsHeaders() });
      }
      if (request.method !== "POST") {
        return json({ error: "method_not_allowed" }, 405, { Allow: "POST, OPTIONS" });
      }
      return this.forwardMcp(request);
    }
    return json({ error: "not_found" }, 404);
  }

  async connectNode(request) {
    if (request.method !== "GET" || request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return json({ error: "websocket_upgrade_required" }, 426);
    }

    const secret = request.headers.get("X-PickPico-Relay-Secret")
      || request.headers.get("X-MCPocket-Relay-Secret")
      || "";
    if (secret.length < 24) {
      return json({ error: "relay_secret_required" }, 401);
    }

    const incomingHash = await sha256(secret);
    const storedHash = await this.ctx.storage.get("relaySecretHash");
    if (!storedHash) {
      await this.ctx.storage.put("relaySecretHash", incomingHash);
    } else if (!constantTimeEqual(storedHash, incomingHash)) {
      return json({ error: "relay_secret_rejected" }, 403);
    }

    for (const existing of this.nodeSockets()) {
      try {
        existing.close(1012, "Replaced by a newer PickPico connection");
      } catch (_) {
      }
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    const requestedConnectionId = request.headers.get("X-PickPico-Connection-Id") || "";
    const connectionId = /^[A-Za-z0-9_-]{8,128}$/.test(requestedConnectionId)
      ? requestedConnectionId
      : crypto.randomUUID();
    this.ctx.acceptWebSocket(server, ["node"]);
    server.serializeAttachment({
      role: "node",
      connectionId,
      connectedAt: new Date().toISOString(),
      lastHeartbeatAt: Date.now(),
    });
    return new Response(null, { status: 101, webSocket: client });
  }

  async forwardMcp(request) {
    const sockets = this.nodeSockets();
    // Never route through a socket that has already stopped heartbeating. Among
    // healthy sockets, prefer the freshest connection and let delivery ACK be
    // the final end-to-end proof that the phone received this MCP request.
    // A suspended phone cannot send heartbeats (its timers stop with the CPU), yet an inbound
    // frame wakes it. So heartbeat age only ranks sockets here; it never rejects one.
    let socket = selectHealthiestSocket(
      sockets,
      (candidate) => this.socketHeartbeatAgeMs(candidate),
      Number.MAX_SAFE_INTEGER,
    );
    // Wake before dispatch, so recovery never retries an action whose result
    // was lost. Only authorized MCP requests reach here. Do not wake for schema
    // discovery/background polling: high-priority pushes represent actual work.
    if (!socket || this.socketHeartbeatAgeMs(socket) > 15_000
        || socket.deserializeAttachment?.()?.interactive !== true) {
      let rpc;
      try { rpc = await request.clone().json(); } catch (_) { }
      const wakeStarted = Date.now();
      if ((rpc?.method === "tools/call" || rpc?.method === "initialize") && await this.wakePhone()) {
        const pushStatus = await this.ctx.storage.get("pushStatus") || {};
        // During the cooldown, a heartbeat after the existing wake is enough;
        // do not make every follow-up command wait for another 10-second tick.
        const readySince = Math.min(wakeStarted, pushStatus.lastSentAtMs || wakeStarted);
        socket = await this.waitForReadySocket(20_000, readySince);
      }
    }
    if (!socket) {
      let rpc;
      try { rpc = await request.json(); } catch { return json({ error: "node_offline" }, 503, corsHeaders()); }
      return json(offlineResult(rpc, sockets.length, sockets.map(s => this.socketHeartbeatAgeMs(s))), 200, corsHeaders());
    }

    const ackTimeoutMs = deliveryAckTimeoutMs(
      this.socketHeartbeatAgeMs(socket),
      HEARTBEAT_FRESH_MS,
      DELIVERY_ACK_TIMEOUT_MS,
      LATE_NODE_DELIVERY_ACK_TIMEOUT_MS,
    );
    const body = await request.text();
    const requestId = crypto.randomUUID();
    const headers = {};
    for (const name of [
      "content-type",
      "accept",
      "mcp-protocol-version",
      "mcp-method",
      "mcp-name",
    ]) {
      const value = request.headers.get(name);
      if (value) headers[name] = value;
    }
    const publicPath = new URL(request.url).pathname;
    if (publicPath.startsWith("/v3/") || publicPath.startsWith("/v4/")) {
      headers["x-pickpico-tool-profile"] = "thin-v1";
    }

    const responsePromise = new Promise((resolve) => {
      const timeout = setTimeout(() => {
        this.pending.delete(requestId);
        resolve({
          status: 504,
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ error: "node_timeout" }),
        });
      }, REQUEST_TIMEOUT_MS);
      const ackTimer = setTimeout(() => {
        const pending = this.pending.get(requestId);
        if (!pending || pending.acked) return;
        clearTimeout(pending.timeout);
        this.pending.delete(requestId);
        pending.resolve({
          status: 503,
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ error: "node_delivery_timeout" }),
        });
        try {
          socket.close(1012, "PickPico request delivery ACK timed out");
        } catch (_) {
        }
      }, ackTimeoutMs);
      this.pending.set(requestId, { resolve, timeout, ackTimer, acked: false, socket });
    });

    try {
      socket.send(JSON.stringify({
        type: "request",
        requestId,
        method: "POST",
        headers,
        body,
      }));
    } catch (_) {
      const pending = this.pending.get(requestId);
      if (pending) {
        clearTimeout(pending.timeout);
        if (pending.ackTimer) clearTimeout(pending.ackTimer);
      }
      this.pending.delete(requestId);
      return json({ error: "node_disconnected" }, 503, corsHeaders());
    }

    const proxied = await responsePromise;
    const outgoingHeaders = new Headers(corsHeaders());
    for (const [name, value] of Object.entries(proxied.headers || {})) {
      if (typeof value === "string" && value) outgoingHeaders.set(name, value);
    }
    return new Response(proxied.body || "", {
      status: Number(proxied.status) || 502,
      headers: outgoingHeaders,
    });
  }

  async webSocketMessage(ws, message) {
    if (typeof message !== "string") return;
    let payload;
    try {
      payload = JSON.parse(message);
    } catch (_) {
      return;
    }
    if (payload?.type === "push_register") {
      const token = payload.token;
      if (typeof token !== "string" || token.length < 20 || token.length > 4096) return;
      await this.ctx.storage.put("pushToken", token);
      await this.ctx.storage.put("pushStatus", { configured: !!this.env.FCM_SERVICE_ACCOUNT,
        registered: true, registeredAt: new Date().toISOString() });
      ws.send(JSON.stringify({ type: "push_registered", enabled: !!this.env.FCM_SERVICE_ACCOUNT }));
      return;
    }
    if (payload?.type === "ping" && typeof payload.nonce === "string" && payload.nonce) {
      const attachment = ws.deserializeAttachment?.() || {};
      ws.serializeAttachment({
        ...attachment,
        role: "node",
        lastHeartbeatAt: Date.now(),
        interactive: typeof payload.interactive === "boolean" ? payload.interactive : attachment.interactive,
      });
      try {
        ws.send(JSON.stringify({ type: "pong", nonce: payload.nonce, serverTime: Date.now() }));
        for (const ready of this.readyWaiters) ready(ws);
      } catch (_) {
      }
      return;
    }
    if (payload?.type === "request_ack" && typeof payload.requestId === "string") {
      const pending = this.pending.get(payload.requestId);
      if (!pending || pending.socket !== ws) return;
      pending.acked = true;
      if (pending.ackTimer) {
        clearTimeout(pending.ackTimer);
        pending.ackTimer = null;
      }
      const attachment = ws.deserializeAttachment?.() || {};
      ws.serializeAttachment({
        ...attachment,
        role: "node",
        lastHeartbeatAt: Date.now(),
      });
      return;
    }
    if (payload?.type !== "response" || typeof payload.requestId !== "string") return;

    const pending = this.pending.get(payload.requestId);
    if (!pending || pending.socket !== ws) return;
    clearTimeout(pending.timeout);
    if (pending.ackTimer) clearTimeout(pending.ackTimer);
    this.pending.delete(payload.requestId);
    const attachment = ws.deserializeAttachment?.() || {};
    ws.serializeAttachment({
      ...attachment,
      role: "node",
      lastHeartbeatAt: Date.now(),
    });
    pending.resolve({
      status: payload.status,
      headers: payload.headers || {},
      body: payload.body || "",
    });
  }

  async alarm() {
    await cleanupOAuth(this);
  }

  async webSocketClose(ws, code, reason) {
    this.failPendingForSocket(ws, "node_disconnected");
    await this.recordDisconnect(ws, `close:${code}${reason ? ` ${reason}` : ""}`);
  }

  async webSocketError(ws, error) {
    this.failPendingForSocket(ws, "node_disconnected");
    const detail = error instanceof Error ? error.message : String(error || "unknown websocket error");
    await this.recordDisconnect(ws, `error:${detail}`);
  }

  nodeSockets() {
    return this.ctx.getWebSockets("node");
  }

  async wakePhone() {
    if (this.wakeInFlight) return this.wakeInFlight;
    this.wakeInFlight = (async () => {
      const status = await this.ctx.storage.get("pushStatus") || {};
      // Coalesce concurrent requests and cap retries without producing a stream
      // of notifications when the phone is offline.
      if (status.lastSentAtMs && Date.now() - status.lastSentAtMs < 15_000) return true;
      const token = await this.ctx.storage.get("pushToken");
      const result = await sendWake(this.env, token, crypto.randomUUID());
      console.log("push_wake", JSON.stringify({ ...result, registered: !!token }));
      if (result.unregistered) await this.ctx.storage.delete("pushToken");
      await this.ctx.storage.put("pushStatus", { ...status,
        configured: !!this.env.FCM_SERVICE_ACCOUNT, registered: !!token && !result.unregistered,
        lastAttemptAt: new Date().toISOString(), lastResult: result.reason,
        ...(result.sent ? { lastSentAtMs: Date.now() } : {}),
      });
      return result.sent;
    })();
    try { return await this.wakeInFlight; } finally { this.wakeInFlight = null; }
  }

  waitForReadySocket(timeoutMs, sinceMs = 0) {
    const current = selectHealthiestSocket(this.nodeSockets().filter(s =>
      Number(s.deserializeAttachment?.()?.lastHeartbeatAt) >= sinceMs), s => this.socketHeartbeatAgeMs(s), HEARTBEAT_FRESH_MS);
    if (current) return Promise.resolve(current);
    return new Promise(resolve => {
      const finish = socket => { clearTimeout(timer); this.readyWaiters.delete(finish); resolve(socket); };
      const timer = setTimeout(() => finish(null), timeoutMs);
      this.readyWaiters.add(finish);
    });
  }

  socketHeartbeatAgeMs(socket) {
    const attachment = socket?.deserializeAttachment?.() || {};
    const lastHeartbeatAt = Number(attachment.lastHeartbeatAt);
    if (!Number.isFinite(lastHeartbeatAt) || lastHeartbeatAt <= 0) return Infinity;
    return Math.max(0, Date.now() - lastHeartbeatAt);
  }

  isSocketHealthy(socket) {
    return socket.readyState === 1 && this.socketHeartbeatAgeMs(socket) <= HEARTBEAT_STALE_MS;
  }

  async recordDisconnect(socket, reason) {
    const attachment = socket?.deserializeAttachment?.() || {};
    try {
      await this.ctx.storage.put("lastDisconnect", {
        connectionId: attachment.connectionId || null,
        connectedAt: attachment.connectedAt || null,
        lastHeartbeatAt: Number(attachment.lastHeartbeatAt) || null,
        disconnectedAt: new Date().toISOString(),
        reason: reason || "unknown",
      });
    } catch (_) {
    }
  }

  failPendingForSocket(socket, error) {
    for (const [requestId, pending] of pendingEntriesForSocket(this.pending, socket)) {
      clearTimeout(pending.timeout);
      if (pending.ackTimer) clearTimeout(pending.ackTimer);
      pending.resolve({
        status: 503,
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ error }),
      });
      this.pending.delete(requestId);
    }
  }
}

function corsHeaders() {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "POST, OPTIONS",
    "Access-Control-Allow-Headers": "Authorization, Content-Type, Accept, MCP-Protocol-Version, Mcp-Method, Mcp-Name",
    "Access-Control-Expose-Headers": "MCP-Protocol-Version",
  };
}

function json(value, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(value), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      ...extraHeaders,
    },
  });
}

async function sha256(value) {
  const bytes = new TextEncoder().encode(value);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
}

function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
