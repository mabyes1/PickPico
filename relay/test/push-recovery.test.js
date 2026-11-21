import assert from "node:assert/strict";
import test from "node:test";
import { build } from "esbuild";

const bundle = await build({ entryPoints: [new URL("../src/index.js", import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, "$1")],
  bundle: true, write: false, format: "esm", platform: "neutral", mainFields: ["module", "main"],
  plugins: [{ name: "durable-object-test-base", setup(build) {
    build.onResolve({ filter: /^cloudflare:workers$/ }, () => ({ path: "base", namespace: "test" }));
    build.onLoad({ filter: /.*/, namespace: "test" }, () => ({ contents: "export class DurableObject {} export class WorkerEntrypoint {}" }));
  } }] });
const { NodeRelay } = await import(`data:text/javascript;base64,${Buffer.from(bundle.outputFiles[0].text + "\n//# sourceURL=pickpico-relay-test.js").toString("base64")}`);

function setup() {
  const storage = new Map();
  const sockets = [];
  const relay = new NodeRelay({ storage: { get: k => storage.get(k), put: (k,v) => storage.set(k,v), delete: k => storage.delete(k) }, getWebSockets: () => sockets }, {});
  return { relay, sockets, storage };
}

test("wake happens before dispatch and replacement receives the action exactly once", async () => {
  const { relay, sockets } = setup();
  let wake = 0, sends = 0;
  relay.wakePhone = async () => { wake++; return true; };
  const request = new Request("https://test/v4/nodes/test-node/mcp", { method: "POST", body: JSON.stringify({ jsonrpc: "2.0", id: 42, method: "tools/call", params: { name: "phone.lock" } }) });
  const response = relay.forwardMcp(request);
  await new Promise(resolve => setTimeout(resolve, 30));
  assert.equal(wake, 1);
  assert.equal(sends, 0, "no action is dispatched before wake readiness");
  let attachment = { lastHeartbeatAt: 0 };
  const socket = { readyState: 1, deserializeAttachment: () => attachment, serializeAttachment: value => { attachment = value; },
    send: raw => {
      const payload = JSON.parse(raw);
      if (payload.type !== "request") return;
      sends++;
      queueMicrotask(() => relay.webSocketMessage(socket, JSON.stringify({ type: "response", requestId: payload.requestId, status: 200, body: "done" })));
    } };
  sockets.push(socket);
  await relay.webSocketMessage(socket, JSON.stringify({ type: "ping", nonce: "wake-ready" }));
  assert.equal(await (await response).text(), "done");
  assert.equal(sends, 1);
  assert.equal(relay.readyWaiters.size, 0);
});

test("readiness timeout clears waiter without dispatch", async () => {
  const { relay } = setup();
  assert.equal(await relay.waitForReadySocket(5), null);
  assert.equal(relay.readyWaiters.size, 0);
});

test("push token registration only returns readiness, never exposes token in status", async () => {
  const { relay, storage } = setup();
  let reply;
  await relay.webSocketMessage({ send: text => { reply = JSON.parse(text); } }, JSON.stringify({ type: "push_register", token: "private-device-token-123456789" }));
  assert.ok(storage.get("pushToken"));
  assert.equal(JSON.stringify(storage.get("pushStatus")).includes("private-device-token"), false);
  assert.equal(reply.type, "push_registered");
});

for (const name of ["server_info", "ui_type", "ui_perform", "command_run"]) {
  test(`${name}: socket replacement keeps RPC identity and only retries reads`, async () => {
    const { relay, sockets } = setup();
    let sends = 0;
    const socket = { readyState: 1, deserializeAttachment: () => ({ lastHeartbeatAt: Date.now(), interactive: true }),
      serializeAttachment() {}, send(raw) {
        const message = JSON.parse(raw); sends++;
        queueMicrotask(() => {
          if (sends === 1) {
            this.readyState = 3; sockets.push({ ...this, readyState: 1 });
            relay.webSocketClose(this, 1012, "replacement");
          } else relay.webSocketMessage(this, JSON.stringify({ type: "response", requestId: message.requestId,
            status: 200, body: JSON.stringify({ jsonrpc: "2.0", id: 77, result: { ok: true } }) }));
        });
      } };
    sockets.push(socket);
    const response = await relay.forwardMcp(new Request("https://test/v4/nodes/test-node/mcp", { method: "POST",
      body: JSON.stringify({ jsonrpc: "2.0", id: 77, method: "tools/call", params: { name,
        arguments: { commandId: "app.update_latest" } } }) }));
    assert.equal(response.status, 200);
    const rpc = await response.json(); assert.equal(rpc.id, 77);
    assert.equal(sends, name === "server_info" ? 2 : 1);
    if (name !== "server_info") {
      assert.equal(rpc.result.isError, true);
      assert.equal(rpc.result.structuredContent.executionState, "unknown");
      assert.ok(rpc.result.structuredContent.requestId);
    } else assert.equal(rpc.result.ok, true);
    assert.equal(relay.pending.size, 0);
  });
}
test("a send failure reports not started, and loopback failure retains an unknown outcome", async () => {
  for (const failsBeforeSend of [true, false]) {
    const { relay, sockets } = setup();
    const socket = { readyState: 1, deserializeAttachment: () => ({ lastHeartbeatAt: Date.now(), interactive: true }),
      send: raw => {
        if (failsBeforeSend) throw Error("closed");
        const message = JSON.parse(raw);
        queueMicrotask(() => relay.webSocketMessage(socket, JSON.stringify({ type: "response",
          requestId: message.requestId, status: 502, body: "loopback_proxy_failed" })));
      } };
    sockets.push(socket);
    const result = await (await relay.forwardMcp(new Request("https://test/v4/nodes/test-node/mcp", { method: "POST",
      body: JSON.stringify({ id: 88, method: "tools/call", params: { name: "ui_type" } }) }))).json();
    assert.equal(result.result.structuredContent.executionState, failsBeforeSend ? "not_started" : "unknown");
    assert.equal(relay.pending.size, 0);
  }
});
