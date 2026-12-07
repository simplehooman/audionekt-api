# ADR-0000: Context and product scope

**Status:** accepted · 2026-12-06

## Context

Audionekt is a social network for local musicians, built around a map of their scene. Chicago is the first metro.

- **Name:** Audionekt, domain owned. Brytemode is the separate design system the UI will adopt.
- **Goal:** learn and own the full stack end to end, with the door open to a real product later. The product edge is UX and branding.
- **Constraints:** solo builder; a single-user POC, dogfooded, for a long time; runs locally until it is in a state worth deploying; free-tier tooling only.
- **How it gets built:** largely by Devin, with the owner setting architecture and drafting tickets.
- **Horizon:** months, not years.

## Product scope

v1 is a map of the Chicago music scene that is useful with zero other users, plus enough social layer to dogfood.

| Area | v1 | Later | Out of scope |
| --- | --- | --- | --- |
| Map | Venues and shows (seeded), studios and record stores as layers | More metros | |
| Events | Browse seeded shows; create DIY shows in-app | Notifications for upcoming events | Ticket sales |
| Social | Profiles; bidirectional friends (request, accept, connected) | Verified credits graph; multi-user account management | Follow system |
| Commerce | | Gear marketplace (Reverb-style), service storefronts, merch | |
| Messaging | | Realtime chat | |
| Personal | Saved items / watchlist | Gear price-drop alerts | |

## Product rules

- Bands and solo artists are just users; there is no separate artist entity.
- Friends-only, no follows: the product is about relationships.
- The venue is the tracked entity; shows belong to a venue.
- DIY shows are created through Audionekt's own API, never scraped.

## UI shape (frontend repo, after the gate)

- App shell: sidebar with feed, discover, events, gear, places, friends, notifications, messages, profile, search; "my stuff" when signed in; settings and logout pinned to the bottom.
- Events and gear: split layout, card list left, map right; a card opens details in a side panel.
- Discover: full-viewport map filtered by neighborhood, distance and category.
