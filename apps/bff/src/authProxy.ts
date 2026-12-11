import type { RequestHandler } from "express";
import { SESSION_COOKIE, sessionFrom } from "./coreApi.ts";
import type { Logger } from "./logger.ts";

/** Request headers passed through to the core API, besides the session cookie. */
const REQUEST_HEADERS = ["accept", "accept-language", "content-type", "user-agent", "x-audionekt-client"];
/** Response headers not copied back to the browser (hop-by-hop, or recomputed by Express). */
const SKIPPED_RESPONSE_HEADERS = new Set([
  "connection",
  "content-encoding",
  "content-length",
  "keep-alive",
  "set-cookie",
  "trailer",
  "transfer-encoding",
  "upgrade",
]);
const WITHOUT_BODY = new Set(["GET", "HEAD"]);

/**
 * Reverse proxy for `/auth/*` (ADR-0006): sign-in redirects, the OAuth callback, logout and dev
 * login (which the core API answers 404 unless enabled). Status, `Location` and `Set-Cookie` pass
 * through unchanged. `X-Audionekt-Client` is passed through, never added, so a state-changing
 * call still needs the header from the browser and therefore a CORS preflight.
 */
export function authProxy(options: { coreApiUrl: string; timeoutMs: number; fetch: typeof globalThis.fetch }): RequestHandler {
  return async (req, res) => {
    const log = res.locals.log as Logger;
    const headers = new Headers({ "x-request-id": res.locals.requestId as string });
    for (const name of REQUEST_HEADERS) {
      const value = req.get(name);
      if (value !== undefined) headers.set(name, value);
    }
    const session = sessionFrom(req.get("cookie"));
    if (session) headers.set("cookie", `${SESSION_COOKIE}=${session}`);
    // So the core API can build URLs as the browser sees them.
    const host = req.get("host");
    if (host) headers.set("x-forwarded-host", host);
    headers.set("x-forwarded-proto", req.protocol);
    if (req.ip) headers.set("x-forwarded-for", req.ip);

    const body = WITHOUT_BODY.has(req.method) || !Buffer.isBuffer(req.body) ? undefined : (req.body as Buffer);
    let response: Response;
    try {
      response = await options.fetch(`${options.coreApiUrl}${req.originalUrl}`, {
        method: req.method,
        headers,
        ...(body ? { body: new Uint8Array(body) } : {}),
        redirect: "manual",
        signal: AbortSignal.timeout(options.timeoutMs),
      });
    } catch (error) {
      log.warn({ err: error, path: req.originalUrl.split("?")[0] }, "core API auth call failed");
      res.status(502).type("application/problem+json").json({ status: 502, title: "Bad Gateway" });
      return;
    }

    res.status(response.status);
    response.headers.forEach((value, name) => {
      if (!SKIPPED_RESPONSE_HEADERS.has(name)) res.setHeader(name, value);
    });
    const cookies = response.headers.getSetCookie();
    if (cookies.length > 0) res.setHeader("set-cookie", cookies);
    // A redirect back to the core API itself would bypass the BFF; keep the browser on this origin.
    const location = response.headers.get("location");
    if (location?.startsWith(`${options.coreApiUrl}/`)) res.setHeader("location", location.slice(options.coreApiUrl.length));
    res.end(Buffer.from(await response.arrayBuffer()));
  };
}
