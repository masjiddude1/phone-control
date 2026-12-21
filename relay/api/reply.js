// The phone posts its answer here; the waiting /mcp call picks it up.
import { redis } from "../lib/redis.js";
import { validToken, bearer } from "../lib/auth.js";

export default async function handler(req, res) {
  const token = bearer(req);
  if (!validToken(token) || req.method !== "POST") return res.status(401).send("no");
  const r = typeof req.body === "string" ? JSON.parse(req.body) : req.body;
  if (!r || typeof r.id !== "string" || !/^[0-9a-f-]{36}$/.test(r.id)) return res.status(400).send("bad");
  await redis("RPUSH", `r:${r.id}`, JSON.stringify({ status: r.status, contentType: r.contentType, body: r.body }));
  await redis("EXPIRE", `r:${r.id}`, "60");
  return res.status(200).send("ok");
}
