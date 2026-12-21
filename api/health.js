import { redis } from "../lib/redis.js";
export default async function handler(req, res) {
  try {
    await redis("PING");
    let blocking = "yes";
    try { await redis("BLPOP", "health:none", "1"); } catch (e) { blocking = "no (" + e.message + ")"; }
    res.status(200).send("Phone Control relay: OK. Blocking waits: " + blocking);
  } catch (e) { res.status(500).send("Relay running, but storage isn't connected: " + e.message); }
}
