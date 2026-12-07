# ADR-0006: Identity and sign-in

**Status:** accepted · 2026-12-06

## Decision

OAuth only, via Discord and Twitch; no passwords.

- **Why Discord and Twitch:** that's where producers and musicians already have accounts, so signup is one click.
- **Discord `connections` scope:** returns the user's linked accounts on other platforms, a cold-start route to verified platform identity without direct API partnerships. Feeds the credits graph later.
- **Ruled out:** SoundCloud (API closed to new third-party integrations).
- **Sessions:** issued by the core API (Spring Security OAuth2 client); the BFF forwards the session, the realtime service validates the same token.

## Consequences

No account recovery or password flows to build. A user who loses both providers loses access; acceptable for a POC.
