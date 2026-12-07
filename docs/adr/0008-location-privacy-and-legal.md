# ADR-0008: Location privacy and legal

**Status:** accepted · 2026-12-06

## Decision

Private locations are fuzzed by default, and every legally sensitive feature ships behind a feature flag.

- **Fuzzing:** DIY show and gear listing locations display a jittered public point. The exact location is revealed only when the host or seller enables it, or a transaction is confirmed.
- **DIY shows at home:** disclosing a home address is the host's choice, covered by a disclaimer/waiver at creation.
- **Feature flags:** risky features (DIY shows, gear sales, storefronts) stay flagged while the owner is the only user. Flags run on LaunchDarkly's free Developer plan and are evaluated only in the core API (and the BFF if needed) to stay within its 5 service-connection limit. Each feature is rolled out deliberately, with a lawyer or advisor involved, if the project gains traction.
- **Not doing:** ticket sales.

## Consequences

The API must never return an exact private point to anyone but the owner or an approved counterparty; enforce this in the core API, not in clients.
