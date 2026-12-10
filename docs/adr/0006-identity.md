# ADR-0006: Identity and sign-in

**Status:** accepted · 2026-12-06

## Decision

OAuth only, via Discord and Twitch; no passwords.

- **Why Discord and Twitch:** that's where producers and musicians already have accounts, so signup is one click.
- **Discord `connections` scope:** returns the user's linked accounts on other platforms, a cold-start route to verified platform identity without direct API partnerships. Feeds the credits graph later.
- **Ruled out:** SoundCloud (API closed to new third-party integrations).
- **Sessions:** the core API keeps server-side sessions in Postgres (Spring Session JDBC) behind an opaque, `HttpOnly`, `SameSite=Lax` cookie (`Secure` outside local). Sessions are revocable on logout, unlike a JWT. The browser talks only to the BFF, which proxies `/auth/*` to the core API and forwards the session cookie on every core API call. The realtime service (Phase 4) validates a session by asking the core API.
- **CSRF:** the BFF keeps Apollo's CSRF prevention enabled. The core API rejects state-changing requests that lack an `X-Audionekt-Client: bff` header and sends no CORS headers, so a browser on another site cannot make those calls directly.

## Consequences

No account recovery or password flows to build. A user who loses both providers loses access; acceptable for a POC.
