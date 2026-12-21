// Tiny Upstash Redis REST client (no dependencies).
const URL_ = process.env.KV_REST_API_URL || process.env.UPSTASH_REDIS_REST_URL;
const TOKEN = process.env.KV_REST_API_TOKEN || process.env.UPSTASH_REDIS_REST_TOKEN;

export async function redis(...cmd) {
  if (!URL_ || !TOKEN) throw new Error("Redis is not connected to this Vercel project");
  const res = await fetch(URL_, {
    method: "POST",
    headers: { Authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(cmd),
  });
  const j = await res.json();
  if (j.error) throw new Error(j.error);
  return j.result;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// Pops from a list, waiting up to `seconds`. Uses BLPOP; falls back to polling if unsupported.
export async function popWait(key, seconds) {
  try {
    const out = await redis("BLPOP", key, String(seconds));
    return out ? out[1] : null;
  } catch (e) {
    const end = Date.now() + seconds * 1000;
    while (Date.now() < end) {
      const v = await redis("LPOP", key);
      if (v) return v;
      await sleep(700);
    }
    return null;
  }
}
