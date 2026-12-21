// The phone waits here for the next request (long poll).
import { redis, popWait } from "../lib/redis.js";
import { validToken, channel, bearer } from "../lib/auth.js";

export default async function handler(req, res) {
  const token = bearer(req);
  if (!validToken(token)) return res.status(401).send("no");
  const ch = channel(token);
  await redis("SET", `alive:${ch}`, "1", "EX", "90");
  const item = await popWait(`q:${ch}`, 25);
  if (!item) return res.status(204).end();
  res.setHeader("Content-Type", "application/json");
  return res.status(200).send(item);
}
