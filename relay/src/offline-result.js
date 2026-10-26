export function relayFailure(rpc, error, requestId = null, executionState = "unknown", details = {}) {
  const state = { error, requestId, executionState, commandDispatched: executionState === "not_started" ? false : null,
    recovery: executionState === "not_started" ? "Retry when connected." : "Check command_status or the result before repeating a write.", ...details };
  return rpc?.method === "tools/call" && rpc.id !== undefined
    ? { jsonrpc: "2.0", id: rpc.id, result: { isError: true,
        content: [{ type: "text", text: JSON.stringify(state) }], structuredContent: state } }
    : { jsonrpc: "2.0", id: rpc?.id ?? null, error: { code: -32001, message: error, data: state } };
}

export function offlineResult(rpc, socketCount, heartbeatAges) {
  const ages = heartbeatAges.filter(Number.isFinite);
  return relayFailure(rpc, "node_offline", null, "not_started", {
    reason: socketCount ? "heartbeat_stale" : "no_device_connection",
    lastHeartbeatAgeMs: ages.length ? Math.min(...ages) : null, causeConfidence: "unknown" });
}
