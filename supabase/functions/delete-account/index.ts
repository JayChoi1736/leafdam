// Deletes the caller's account at once, without a grace period (docs/withdrawal.md, TW-1..TW-4).
//
// 1. rpc/begin_withdrawal with the caller's own session, which must be a fresh sign-in (the app
//    re-authenticates first). One transaction marks the account withdrawn, ends every session of it
//    and bans new sign-ins: from its commit on, every request and token refresh of the account is
//    refused on every device, although nothing has been deleted yet.
// 2. With the service key: the photo objects through the Storage API (bytes included), then the
//    records (rpc/finish_withdrawal refuses while an object is left), then the auth user. A failed
//    step stops the run; the account stays withdrawn and refused, and a call with the service key
//    or the sweep secret (WITHDRAWAL_SWEEP_SECRET) as bearer finishes every withdrawal left. A
//    hosted project makes that call on a schedule (private.sweep_withdrawals, docs/withdrawal.md).
//
// Answers to the account: 200 {"status": "deleted"} when everything is gone, 202 {"status":
// "withdrawn"} when the rest waits for that retry, else begin_withdrawal's error as PostgREST gave it
// (401 session_revoked or account_deleted, 403 reauthentication_required). To the service key or
// the sweep secret: 200 {"finished": n, "pending": m}.
//
// No imports: plain fetch against the stack's own REST, Storage and Auth APIs.

/**
 * A project API key: the one named `default` in the key dictionary a hosted project provides
 * (SUPABASE_PUBLISHABLE_KEYS, SUPABASE_SECRET_KEYS), else the legacy key the local stack provides.
 */
function projectKey(dictionary: string, legacy: string): string {
  const key = JSON.parse(Deno.env.get(dictionary) ?? "null")?.default;
  return typeof key === "string" && key !== "" ? key : Deno.env.get(legacy) ?? "";
}

const api = Deno.env.get("SUPABASE_URL") ?? "";
const anonKey = projectKey("SUPABASE_PUBLISHABLE_KEYS", "SUPABASE_ANON_KEY");
const serviceKey = projectKey("SUPABASE_SECRET_KEYS", "SUPABASE_SERVICE_ROLE_KEY");
const retryBearers = [Deno.env.get("WITHDRAWAL_SWEEP_SECRET"), serviceKey, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")];
const BUCKET = "growth-photos";
const service = { apikey: serviceKey, Authorization: `Bearer ${serviceKey}` };

function answer(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function sameSecret(a: string, b: string): boolean {
  if (a.length !== b.length || b.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

function mayFinishWaitingWithdrawals(bearer: string): boolean {
  return retryBearers.some((secret) => sameSecret(bearer, secret ?? ""));
}

function rpc(name: string, headers: Record<string, string>, body: unknown = {}): Promise<Response> {
  return fetch(`${api}/rest/v1/rpc/${name}`, {
    method: "POST",
    headers: { ...headers, "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
}

/** Photos, then records, then the auth user of an account begin_withdrawal marked. False when a step failed. */
async function finish(userId: string): Promise<boolean> {
  try {
    const listed = await rpc("withdrawal_objects", service, { target: userId });
    if (!listed.ok) {
      await listed.body?.cancel();
      return false;
    }
    const names: string[] = await listed.json();
    for (let i = 0; i < names.length; i += 100) {
      const removed = await fetch(`${api}/storage/v1/object/${BUCKET}`, {
        method: "DELETE",
        headers: { ...service, "Content-Type": "application/json" },
        body: JSON.stringify({ prefixes: names.slice(i, i + 100) }),
      });
      await removed.body?.cancel();
      if (!removed.ok) return false;
    }
    const records = await rpc("finish_withdrawal", service, { target: userId });
    await records.body?.cancel();
    if (!records.ok) return false;
    const user = await fetch(`${api}/auth/v1/admin/users/${userId}`, { method: "DELETE", headers: service });
    await user.body?.cancel();
    return user.ok || user.status === 404;
  } catch {
    return false;
  }
}

Deno.serve(async (request) => {
  if (request.method !== "POST") return answer(405, { message: "method not allowed" });
  const header = request.headers.get("Authorization") ?? "";
  const token = header.startsWith("Bearer ") ? header.slice("Bearer ".length) : "";
  if (token === "") return answer(401, { message: "session_revoked" });

  if (mayFinishWaitingWithdrawals(token)) {
    const pending = await rpc("pending_withdrawals", service);
    if (!pending.ok) return answer(502, { message: "could not read pending withdrawals" });
    const ids: string[] = await pending.json();
    let finished = 0;
    for (const id of ids) if (await finish(id)) finished++;
    return answer(200, { finished, pending: ids.length - finished });
  }

  const begun = await rpc("begin_withdrawal", { apikey: anonKey, Authorization: `Bearer ${token}` });
  const text = await begun.text();
  if (!begun.ok) return new Response(text, { status: begun.status, headers: { "Content-Type": "application/json" } });
  const userId: string = JSON.parse(text).user_id;
  return (await finish(userId)) ? answer(200, { status: "deleted" }) : answer(202, { status: "withdrawn" });
});
