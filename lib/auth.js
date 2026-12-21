import crypto from "node:crypto";
export const validToken = (t) => typeof t === "string" && /^[A-Za-z0-9]{32}$/.test(t);
// The phone's secret key is never stored; requests are routed by its hash.
export const channel = (t) => crypto.createHash("sha256").update(t).digest("hex");
export function bearer(req) {
  const h = req.headers["authorization"] || "";
  return h.startsWith("Bearer ") ? h.slice(7).trim() : "";
}
