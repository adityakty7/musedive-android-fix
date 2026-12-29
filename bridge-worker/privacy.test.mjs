import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";

// Unit-test the actual worker logic with an in-memory DurableObject API stub;
// no Cloudflare account, real keys, storage or device is contacted.
const text = await readFile(new URL("./src/index.js", import.meta.url), "utf8");
const source = text.replace('import { DurableObject } from "cloudflare:workers";', 'class DurableObject { constructor(ctx) { this.ctx = ctx; } }');
const { default: worker, Phone } = await import("data:text/javascript;base64," + Buffer.from(source).toString("base64"));
const defs = {
  "phone.screen": { description: "Read screen", required: {}, optional: {} },
  "context.pull": { description: "Old collector", required: {}, optional: {} },
};
const statements = [];
const ctx = {
  storage: {
    async get() { return defs; },
    sql: { exec(statement) { statements.push(statement); return [{ name: "leased_until" }]; } },
  },
  getWebSockets() { return []; },
};
const phone = new Phone(ctx);
const env = { PHONE_KEY: "test-phone", MCP_KEY: "test-mcp", PHONE: { idFromName: () => "main", get: () => phone } };
const req = (path, token, message) => new Request("https://example.invalid" + path, {
  method: message ? "POST" : "GET",
  headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
  ...(message ? { body: JSON.stringify(message) } : {}),
});
test("context endpoints unavailable even with valid keys", async () => {
  for (const token of ["test-phone", "test-mcp"]) {
    for (const path of ["/context-push", "/context-delete"]) {
      assert.equal((await worker.fetch(req(path, token, { events: [] }), env)).status, 404);
    }
  }
});
test("tool listing and calls preserve explicit phone controls but reject context tools", async () => {
  const rpc = async (method, params = {}) => (await worker.fetch(req("/mcp", "test-mcp", { jsonrpc: "2.0", id: 1, method, params }), env)).json();
  assert.deepEqual((await rpc("tools/list")).result.tools.map(t => t.name), ["phone_screen"]);
  for (const name of ["context_pull", "context_ack", "context_delete"]) {
    const result = (await rpc("tools/call", { name })).result;
    assert.equal(result.isError, true);
    assert.match(result.content[0].text, /unknown tool/);
  }
  const result = (await rpc("tools/call", { name: "phone_screen" })).result;
  assert.match(result.content[0].text, /phone offline/);
});
test("status keeps separated bearer authentication and seven-day retention only", async () => {
  assert.equal((await worker.fetch(req("/status", "test-phone"), env)).status, 401);
  assert.equal((await worker.fetch(req("/phone-status", "test-mcp"), env)).status, 401);
  const result = await worker.fetch(req("/status", "test-mcp"), env);
  assert.equal(result.status, 200);
  assert.equal((await result.json()).context_pending, undefined);
  const deletes = statements.filter(s => s.startsWith("DELETE"));
  assert.deepEqual(deletes, ["DELETE FROM context_events WHERE ts < ?"]);
});
