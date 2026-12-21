import { redis } from "../lib/redis.js";
export default async function handler(req, res) {
  try { await redis("PING"); res.status(200).send("Phone Control relay: OK"); }
  catch (e) { res.status(500).send("Relay running, but storage isn't connected: " + e.message); }
}
