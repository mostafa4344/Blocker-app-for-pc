// ============================================================================
// Dashboard single-file version — shared helpers inlined. Paste this whole file
// as the function's index.ts in the Supabase dashboard (Edge Functions editor).
// ============================================================================
import { createClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { create, verify, getNumericDate } from "https://deno.land/x/djwt@v3.0.2/mod.ts";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*", // TODO: set to your web origin in prod
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-device-jwt",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};
function handleOptions(): Response { return new Response("ok", { headers: corsHeaders }); }
function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status, headers: { ...corsHeaders, "Content-Type": "application/json" },
  });
}
function serviceClient() {
  return createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, {
    auth: { persistSession: false, autoRefreshToken: false },
  });
}
const _enc = new TextEncoder();
async function _jwtKey(): Promise<CryptoKey> {
  const secret = Deno.env.get("DEVICE_JWT_SECRET");
  if (!secret) throw new Error("DEVICE_JWT_SECRET not set");
  return await crypto.subtle.importKey("raw", _enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]);
}
async function mintDeviceJwt(deviceId: string): Promise<string> {
  const ttlDays = Number(Deno.env.get("DEVICE_JWT_TTL_DAYS") ?? "30");
  return await create({ alg: "HS256", typ: "JWT" },
    { sub: deviceId, device_id: deviceId, scope: "device", exp: getNumericDate(ttlDays * 86400) },
    await _jwtKey());
}
async function verifyDeviceJwt(token: string): Promise<string | null> {
  try {
    const p = await verify(token, await _jwtKey());
    if (p.scope !== "device" || typeof p.device_id !== "string") return null;
    return p.device_id;
  } catch { return null; }
}
function deviceTokenFromRequest(req: Request): string | null { return req.headers.get("x-device-jwt"); }
// ============================================================================
// push-command
// ----------------------------------------------------------------------------
// Called by the PARENT web app (Supabase Auth user JWT) to send a command to a
// device and nudge it awake via FCM. Unlike the device functions, this one
// authenticates a *parent* and checks family ownership.
//
// Why a function (not a plain insert)? Because we also need to send the FCM
// wake signal, and the FCM server key must stay server-side.
//
// Note: the row insert itself is also allowed by RLS (cmd_insert) for the owner,
// but doing it here lets us attach the push in one trusted step.

const ALLOWED_KINDS = new Set([
  "policy_updated", "lock_now", "unlock", "focus_now", "sync", "unlink", "locate_now",
]);

// ---------------------------------------------------------------------------
// FCM push (HTTP v1 API). Best-effort: if FCM_SERVICE_ACCOUNT is not set, this is
// a no-op and the device still syncs on its WorkManager schedule.
//
// Set the secret to the full JSON of a Firebase service-account key:
//   supabase secrets set FCM_SERVICE_ACCOUNT="$(cat service-account.json)"
// (The legacy `fcm.googleapis.com/fcm/send` + server-key API was shut down in
// 2024, so we use the OAuth2 v1 API.)
// ---------------------------------------------------------------------------
function b64urlFromBytes(bytes: Uint8Array): string {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function b64urlFromString(s: string): string {
  return b64urlFromBytes(new TextEncoder().encode(s));
}
function pemToPkcs8(pem: string): Uint8Array {
  const body = pem.replace(/-----BEGIN PRIVATE KEY-----/, "")
    .replace(/-----END PRIVATE KEY-----/, "").replace(/\s+/g, "");
  const raw = atob(body);
  const out = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i++) out[i] = raw.charCodeAt(i);
  return out;
}
async function getFcmAccessToken(sa: { client_email: string; private_key: string }): Promise<string> {
  const key = await crypto.subtle.importKey(
    "pkcs8", pemToPkcs8(sa.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"],
  );
  const now = Math.floor(Date.now() / 1000);
  const header = b64urlFromString(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = b64urlFromString(JSON.stringify({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now, exp: now + 3600,
  }));
  const signingInput = `${header}.${claims}`;
  const sig = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(signingInput));
  const assertion = `${signingInput}.${b64urlFromBytes(new Uint8Array(sig))}`;
  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  const j = await res.json();
  if (!j.access_token) throw new Error("fcm_token_exchange_failed");
  return j.access_token as string;
}
async function sendFcmWake(pushToken: string) {
  const saJson = Deno.env.get("FCM_SERVICE_ACCOUNT");
  if (!saJson || !pushToken) return; // push is best-effort; polling is the fallback
  try {
    const sa = JSON.parse(saJson) as {
      client_email: string; private_key: string; project_id: string;
    };
    const accessToken = await getFcmAccessToken(sa);
    await fetch(`https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`, {
      method: "POST",
      headers: { "Authorization": `Bearer ${accessToken}`, "Content-Type": "application/json" },
      // Data-only message: a silent nudge to "wake up and call device-sync".
      // Carries NO sensitive payload — the device pulls authoritative state itself.
      body: JSON.stringify({
        message: {
          token: pushToken,
          data: { type: "sync" },
          android: { priority: "high" },
        },
      }),
    });
  } catch { /* ignore; device will poll */ }
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return handleOptions();
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);

  // Authenticate the PARENT using their Supabase user JWT (Authorization header).
  const authHeader = req.headers.get("Authorization") ?? "";
  const userClient = createClient(
    Deno.env.get("SUPABASE_URL")!,
    Deno.env.get("SUPABASE_ANON_KEY")!,
    { global: { headers: { Authorization: authHeader } }, auth: { persistSession: false } },
  );
  const { data: userData, error: uErr } = await userClient.auth.getUser();
  if (uErr || !userData?.user) return json({ error: "unauthenticated" }, 401);

  let body: { device_id?: string; kind?: string; payload?: Record<string, unknown> };
  try { body = await req.json(); } catch { return json({ error: "bad_json" }, 400); }
  if (!body.device_id || !body.kind || !ALLOWED_KINDS.has(body.kind)) {
    return json({ error: "bad_request" }, 400);
  }

  // Ownership check via the user's own RLS-scoped client: can they see this device?
  const { data: dev } = await userClient
    .from("devices").select("id").eq("id", body.device_id).maybeSingle();
  if (!dev) return json({ error: "forbidden" }, 403); // RLS hid it => not their device

  // Insert the command + fetch push token with service role.
  const db = serviceClient();
  const { error: insErr } = await db.from("device_commands").insert({
    device_id: body.device_id, kind: body.kind, payload: body.payload ?? {},
  });
  if (insErr) return json({ error: "enqueue_failed" }, 500);

  const { data: full } = await db
    .from("devices").select("push_token").eq("id", body.device_id).maybeSingle();
  if (full?.push_token) await sendFcmWake(full.push_token);

  return json({ ok: true });
});
