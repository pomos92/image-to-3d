// 이미지3D 서버: fal.ai 키를 보관하고, 사용자별 남은 횟수를 세고, 구글 플레이 결제를 확인한다.
//
// 사용자는 앱이 처음 켜질 때 받은 무작위 ID(= 복구 코드)로 구분한다.
// 모든 요청은 "Authorization: Bearer <ID>" 로 보낸다 (/v1/register 제외).
//
//   POST /v1/register                      → { user, basic, premium }
//   GET  /v1/balance                       → { basic, premium }
//   POST /v1/purchase  {productId, purchaseToken}  → { basic, premium, granted }
//   POST /v1/generate  {engine, image, mime}       → { job, basic, premium }
//   GET  /v1/job/<id>                      → { state: running|done|failed, modelUrl?, error?, basic, premium }

const JOB_TIMEOUT_MS = 15 * 60 * 1000;
const MAX_IMAGE_B64 = 4 * 1024 * 1024;
const FREE_SIGNUPS_PER_IP_PER_DAY = 3;

export default {
  async fetch(req, env) {
    try {
      return await route(req, env);
    } catch (e) {
      if (e instanceof HttpError) return json({ error: e.message }, e.status);
      console.error(e && e.stack || e);
      return json({ error: "서버 오류: " + (e && e.message || e) }, 500);
    }
  },
};

class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "access-control-allow-origin": "*" },
  });
}

async function route(req, env) {
  const url = new URL(req.url);
  const p = url.pathname;
  if (req.method === "OPTIONS") {
    return new Response(null, { headers: {
      "access-control-allow-origin": "*",
      "access-control-allow-headers": "authorization, content-type",
      "access-control-allow-methods": "GET, POST",
    } });
  }
  if (p === "/" || p === "/health") return json({ ok: true, service: "imageto3d" });
  if (p === "/v1/register" && req.method === "POST") return register(req, env);

  const user = await auth(req, env);
  if (p === "/v1/balance" && req.method === "GET") return json(bal(user));
  if (p === "/v1/purchase" && req.method === "POST") return purchase(req, env, user);
  if (p === "/v1/generate" && req.method === "POST") return generate(req, env, user);
  const m = p.match(/^\/v1\/job\/([A-Za-z0-9_-]{1,100})$/);
  if (m && req.method === "GET") return job(env, user, m[1]);
  throw new HttpError(404, "없는 주소예요");
}

// ---------------- 사용자 ----------------

function randomId() {
  const b = new Uint8Array(18);
  crypto.getRandomValues(b);
  return "u" + btoa(String.fromCharCode(...b)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function bal(u) { return { basic: u.basic, premium: u.premium }; }

async function register(req, env) {
  const id = randomId();
  const ip = req.headers.get("cf-connecting-ip") || "unknown";
  const day = new Date().toISOString().slice(0, 10);
  const key = day + ":" + await sha256hex(ip);
  // 같은 인터넷 주소에서 하루에 너무 많이 새로 가입하면 무료 횟수는 주지 않는다 (지웠다 깔기 반복 막기)
  const row = await env.DB.prepare(
    "INSERT INTO signups(key, n) VALUES(?, 1) ON CONFLICT(key) DO UPDATE SET n = n + 1 RETURNING n"
  ).bind(key).first();
  const free = row.n <= FREE_SIGNUPS_PER_IP_PER_DAY ? (parseInt(env.FREE_BASIC || "0", 10) || 0) : 0;
  await env.DB.prepare("INSERT INTO users(id, basic, premium, created) VALUES(?, ?, 0, ?)")
    .bind(id, free, Date.now()).run();
  return json({ user: id, basic: free, premium: 0 });
}

async function auth(req, env) {
  const h = req.headers.get("authorization") || "";
  const id = h.startsWith("Bearer ") ? h.slice(7).trim() : "";
  if (!/^u[A-Za-z0-9_-]{20,40}$/.test(id)) throw new HttpError(401, "사용자 코드가 없어요");
  const u = await env.DB.prepare("SELECT id, basic, premium FROM users WHERE id = ?").bind(id).first();
  if (!u) throw new HttpError(401, "모르는 사용자 코드예요");
  return u;
}

async function reload(env, id) {
  return env.DB.prepare("SELECT id, basic, premium FROM users WHERE id = ?").bind(id).first();
}

async function sha256hex(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(d)].map((x) => x.toString(16).padStart(2, "0")).join("").slice(0, 32);
}

async function body(req) {
  try { return await req.json(); } catch (e) { throw new HttpError(400, "요청 내용이 잘못됐어요"); }
}

// ---------------- 결제 확인 ----------------

function products(env) {
  try { return JSON.parse(env.PRODUCTS || "{}"); } catch (e) { return {}; }
}

async function purchase(req, env, user) {
  const { productId, purchaseToken } = await body(req);
  const prod = products(env)[productId];
  if (!prod) throw new HttpError(400, "모르는 상품이에요: " + productId);
  if (typeof purchaseToken !== "string" || purchaseToken.length < 10 || purchaseToken.length > 1000) {
    throw new HttpError(400, "결제 정보가 잘못됐어요");
  }

  // 이미 처리한 결제면 다시 주지 않는다 (앱이 consume 전에 꺼졌다 켜진 경우 등)
  const seen = await env.DB.prepare("SELECT user_id FROM purchases WHERE token = ?").bind(purchaseToken).first();
  if (seen) {
    const u = await reload(env, user.id);
    return json({ ...bal(u), granted: false, already: true, sameUser: seen.user_id === user.id });
  }

  const info = await googlePurchase(env, productId, purchaseToken);
  // purchaseState: 0 구매됨, 1 취소됨, 2 대기 중
  if (info.purchaseState === 2) throw new HttpError(409, "결제가 아직 끝나지 않았어요 (대기 중)");
  if (info.purchaseState !== 0) throw new HttpError(402, "취소된 결제예요");
  if (info.obfuscatedExternalAccountId && info.obfuscatedExternalAccountId !== user.id) {
    throw new HttpError(403, "다른 사용자의 결제예요");
  }
  const qty = Math.max(1, parseInt(info.quantity || 1, 10) || 1);
  const addB = (prod.basic || 0) * qty, addP = (prod.premium || 0) * qty;

  const res = await env.DB.batch([
    env.DB.prepare(
      "INSERT INTO purchases(token, user_id, product, order_id, basic, premium, created) VALUES(?,?,?,?,?,?,?) ON CONFLICT(token) DO NOTHING"
    ).bind(purchaseToken, user.id, productId, info.orderId || null, addB, addP, Date.now()),
    env.DB.prepare(
      "UPDATE users SET basic = basic + ?, premium = premium + ? WHERE id = ? AND changes() = 1"
    ).bind(addB, addP, user.id),
  ]);
  const granted = res[1].meta.changes === 1;
  const u = await reload(env, user.id);
  return json({ ...bal(u), granted, added: granted ? { basic: addB, premium: addP } : null });
}

let cachedToken = null; // { token, exp }

async function googleAccessToken(env) {
  if (cachedToken && cachedToken.exp > Date.now() + 60000) return cachedToken.token;
  if (!env.GOOGLE_SERVICE_ACCOUNT) throw new HttpError(503, "서버에 구글 결제 확인 설정이 아직 없어요");
  let sa;
  try { sa = JSON.parse(env.GOOGLE_SERVICE_ACCOUNT); } catch (e) { throw new HttpError(503, "구글 서비스 계정 JSON이 잘못됐어요"); }
  const tokenUrl = env.GOOGLE_TOKEN_URL || sa.token_uri || "https://oauth2.googleapis.com/token";
  const now = Math.floor(Date.now() / 1000);
  const enc = (o) => b64url(new TextEncoder().encode(JSON.stringify(o)));
  const unsigned = enc({ alg: "RS256", typ: "JWT" }) + "." + enc({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/androidpublisher",
    aud: tokenUrl,
    iat: now,
    exp: now + 3600,
  });
  const pem = sa.private_key.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const der = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned));
  const jwt = unsigned + "." + b64url(new Uint8Array(sig));
  const r = await fetch(tokenUrl, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: "grant_type=" + encodeURIComponent("urn:ietf:params:oauth:grant-type:jwt-bearer") + "&assertion=" + jwt,
  });
  const t = await r.json().catch(() => ({}));
  if (!r.ok || !t.access_token) throw new HttpError(503, "구글 로그인 실패: " + (t.error_description || t.error || r.status));
  cachedToken = { token: t.access_token, exp: Date.now() + (t.expires_in || 3600) * 1000 };
  return cachedToken.token;
}

function b64url(bytes) {
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function googlePurchase(env, productId, token) {
  const at = await googleAccessToken(env);
  const base = env.ANDROIDPUBLISHER_BASE || "https://androidpublisher.googleapis.com";
  const u = `${base}/androidpublisher/v3/applications/${encodeURIComponent(env.PACKAGE_NAME)}` +
    `/purchases/products/${encodeURIComponent(productId)}/tokens/${encodeURIComponent(token)}`;
  const r = await fetch(u, { headers: { authorization: "Bearer " + at } });
  const d = await r.json().catch(() => ({}));
  if (r.status === 404 || r.status === 400 || r.status === 410) throw new HttpError(402, "구글에서 찾을 수 없는 결제예요");
  if (!r.ok) throw new HttpError(503, "구글 결제 확인 실패: " + ((d.error && d.error.message) || r.status));
  return d;
}

// ---------------- 3D 만들기 ----------------

const ENGINES = {
  basic: (env) => ({ model: env.BASIC_MODEL || "fal-ai/trellis", input: (img) => ({ image_url: img, texture_size: "1024" }) }),
  premium: (env) => ({ model: env.PREMIUM_MODEL || "tripo3d/tripo/v2.5/image-to-3d", input: (img) => ({ image_url: img, texture: "standard" }) }),
};

function falBase(env) { return env.FAL_QUEUE_BASE || "https://queue.fal.run"; }
function falHeaders(env) {
  if (!env.FAL_KEY) throw new HttpError(503, "서버에 fal.ai 키가 아직 없어요");
  return { authorization: "Key " + env.FAL_KEY, "content-type": "application/json" };
}

async function generate(req, env, user) {
  const { engine, image, mime } = await body(req);
  if (!ENGINES[engine]) throw new HttpError(400, "엔진은 basic 또는 premium 이에요");
  if (typeof image !== "string" || image.length < 100) throw new HttpError(400, "사진이 없어요");
  if (image.length > MAX_IMAGE_B64) throw new HttpError(413, "사진이 너무 커요");
  const type = mime === "image/png" ? "image/png" : "image/jpeg";
  const headers = falHeaders(env);

  // 1) 먼저 1회 차감 (남은 횟수가 없으면 거절)
  const col = engine === "premium" ? "premium" : "basic";
  const dec = await env.DB.prepare(`UPDATE users SET ${col} = ${col} - 1 WHERE id = ? AND ${col} > 0`).bind(user.id).run();
  if (dec.meta.changes !== 1) {
    throw new HttpError(402, engine === "premium" ? "고급 횟수가 없어요. 충전해 주세요." : "남은 횟수가 없어요. 충전해 주세요.");
  }

  // 2) fal.ai 에 작업 맡기기. 실패하면 바로 돌려준다
  const e = ENGINES[engine](env);
  let sub;
  try {
    const r = await fetch(`${falBase(env)}/${e.model}`, {
      method: "POST", headers, body: JSON.stringify(e.input(`data:${type};base64,${image}`)),
    });
    sub = await r.json().catch(() => ({}));
    if (!r.ok || !sub.request_id) throw new Error((sub.detail && JSON.stringify(sub.detail)) || ("HTTP " + r.status));
  } catch (err) {
    await env.DB.prepare(`UPDATE users SET ${col} = ${col} + 1 WHERE id = ?`).bind(user.id).run();
    throw new HttpError(502, "AI 서버에 맡기지 못했어요 (횟수는 돌려드렸어요): " + err.message);
  }
  const statusUrl = sub.status_url || `${falBase(env)}/${e.model}/requests/${sub.request_id}/status`;
  const responseUrl = sub.response_url || `${falBase(env)}/${e.model}/requests/${sub.request_id}`;
  await env.DB.prepare(
    "INSERT INTO jobs(id, user_id, engine, status_url, response_url, state, created) VALUES(?,?,?,?,?, 'running', ?)"
  ).bind(sub.request_id, user.id, engine, statusUrl, responseUrl, Date.now()).run();
  const u = await reload(env, user.id);
  return json({ job: sub.request_id, ...bal(u) });
}

async function failJob(env, j, msg) {
  // running → failed 로 바뀐 경우에만 1회 돌려준다 (두 번 돌려주지 않게)
  const col = j.engine === "premium" ? "premium" : "basic";
  const res = await env.DB.batch([
    env.DB.prepare("UPDATE jobs SET state = 'failed', error = ? WHERE id = ? AND state = 'running'").bind(String(msg).slice(0, 500), j.id),
    env.DB.prepare(`UPDATE users SET ${col} = ${col} + 1 WHERE id = ? AND changes() = 1`).bind(j.user_id),
  ]);
  return res[1].meta.changes === 1;
}

async function job(env, user, id) {
  const j = await env.DB.prepare("SELECT * FROM jobs WHERE id = ? AND user_id = ?").bind(id, user.id).first();
  if (!j) throw new HttpError(404, "없는 작업이에요");
  const out = async (extra) => json({ ...extra, ...bal(await reload(env, user.id)) });
  if (j.state === "done") return out({ state: "done", modelUrl: j.model_url });
  if (j.state === "failed") return out({ state: "failed", error: j.error, refunded: true });

  const headers = falHeaders(env);
  const r = await fetch(j.status_url, { headers });
  const s = await r.json().catch(() => ({}));
  if (r.ok && s.status === "COMPLETED") {
    const rr = await fetch(j.response_url, { headers });
    const d = await rr.json().catch(() => ({}));
    const mesh = d && (d.model_mesh || d.pbr_model || d.base_model);
    if (!rr.ok || !mesh || !mesh.url) {
      const msg = (d && d.detail && (typeof d.detail === "string" ? d.detail : JSON.stringify(d.detail))) || ("HTTP " + rr.status);
      await failJob(env, j, msg);
      return out({ state: "failed", error: "AI가 모델을 만들지 못했어요 (횟수는 돌려드렸어요): " + msg, refunded: true });
    }
    await env.DB.prepare("UPDATE jobs SET state = 'done', model_url = ? WHERE id = ?").bind(mesh.url, j.id).run();
    return out({ state: "done", modelUrl: mesh.url });
  }
  if ((!r.ok && r.status !== 202) || s.status === "FAILED" || s.status === "ERROR" || Date.now() - j.created > JOB_TIMEOUT_MS) {
    const msg = s.error || (s.detail && JSON.stringify(s.detail)) || (Date.now() - j.created > JOB_TIMEOUT_MS ? "시간 초과" : "HTTP " + r.status);
    await failJob(env, j, msg);
    return out({ state: "failed", error: "AI가 모델을 만들지 못했어요 (횟수는 돌려드렸어요): " + msg, refunded: true });
  }
  return out({ state: "running", queue: s.queue_position ?? null, phase: s.status || null });
}
