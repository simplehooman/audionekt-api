# ADR-0008: Location privacy and legal

**Status:** accepted · 2026-12-06

## Decision

Private locations are fuzzed by default, and every legally sensitive feature ships behind a feature flag.

- **Fuzzing:** DIY show and gear listing locations display a jittered public point. The exact location is revealed only when the host or seller enables it, or a transaction is confirmed.
- **User-created shows (recorded 2026-12-09):** user-created shows live in the `shows` table with `source = 'user'` and a host. Each is either at a known venue (public, not fuzzed) or at a private location (an exact point plus a jittered public point; the exact point is revealed only by the host's choice). All user-created show endpoints sit behind the `diy-shows` LaunchDarkly flag. User-created shows are served through GraphQL only, never map tiles.
- **Flag-off viewers (recorded 2026-12-11, #91):** a viewer with `diy-shows` off doesn't see user-created shows at all, not even at the approximate point; they're hidden as if they didn't exist (#85's behavior).
- **Events and notifications (recorded 2026-12-11, Phase 4):** no event, notification or WebSocket message carries a location. They carry IDs and safe display fields; clients fetch details through GraphQL, where these rules apply.
- **DIY shows at home:** disclosing a home address is the host's choice, covered by a disclaimer/waiver at creation.
- **Place submissions:** commercial and public locations only; home studios are not map places in v1 (they belong on user profiles).
- **Feature flags:** risky features (DIY shows, gear sales, storefronts) stay flagged while the owner is the only user. Flags run on LaunchDarkly's free Developer plan and are evaluated only in the core API (and the BFF if needed) to stay within its 5 service-connection limit. Each feature is rolled out deliberately, with a lawyer or advisor involved, if the project gains traction.
- **Not doing:** ticket sales.

## Consequences

The API must never return an exact private point to anyone but the owner or an approved counterparty; enforce this in the core API, not in clients.
