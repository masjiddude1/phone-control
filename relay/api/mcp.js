// Claude (or any MCP client) talks to https://<this-site>/mcp/<secret-key>.
// The request is queued for the phone, and we wait for the phone's answer.
import crypto from "node:crypto";
import { redis, popWait } from "../lib/redis.js";
import { validToken, channel } from "../lib/auth.js";

const rpcError = (id, message) => JSON.stringify({ jsonrpc: "2.0", id: id ?? null, error: { code: -32000, message } });

export default async function handler(req, res) {
  const token = req.query.token;
  if (!validToken(token)) return res.status(404).send("not found");
  if (req.method === "DELETE") return res.status(200).end();
  if (req.method !== "POST") return res.status(405).send("Use POST");

  const body = typeof req.body === "string" ? req.body : JSON.stringify(req.body ?? {});
  let msgId = null;
  try { msgId = JSON.parse(body).id ?? null; } catch {}

  const ch = channel(token);
  if (!(await redis("GET", `alive:${ch}`))) {
    res.setHeader("Content-Type", "application/json");
    return res.status(200).send(rpcError(msgId, "The phone is offline. Make sure Phone Control is on and the phone has internet."));
  }

  const id = crypto.randomUUID();
  await redis("RPUSH", `q:${ch}`, JSON.stringify({ id, body }));
  await redis("EXPIRE", `q:${ch}`, "120");

  const out = await popWait(`r:${id}`, 55);
  if (!out) {
    res.setHeader("Content-Type", "application/json");
    return res.status(200).send(rpcError(msgId, "The phone didn't answer in time."));
  }
  const r = JSON.parse(out);
  if (r.contentType) res.setHeader("Content-Type", r.contentType);
  return res.status(r.status || 200).send(r.body ?? "");
}
