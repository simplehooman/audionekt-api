# ADR-0004: Frontend

**Status:** accepted · 2026-12-06

## Decision

Next.js + React + TypeScript, Apollo Client over GraphQL, MapLibre for every map. The frontend lives in `simplehooman/audionekt-fe` and is not built until API phases 0–4 are complete and demoed (see [roadmap](../roadmap.md)).

| Concern | Choice | Note |
| --- | --- | --- |
| Framework | Next.js (App Router), TypeScript | |
| Data | Apollo Client → GraphQL on the BFF | One schema the UI talks to; services stay REST/events behind it |
| Maps | MapLibre GL, custom component | Built in-house; the hardest and most motivating component |
| Tiles | Basemap: Protomaps PMTiles on Cloudflare R2. Data layers: Martin | Martin serves vector tiles straight from PostGIS views; tiles carry only public data and fuzzed points, never exact private locations |
| UI kit | Brytemode design system (`@simplehooman/brytemode`) | Only UI kit; missing components are added to Brytemode before Phase 5 screens need them |
| Rich text | Tiptap | Chosen over Lexical |
| Complex inputs | Nested and multi-select dropdowns, charts, tables | Showcase components |

## Repo and structure

The frontend lives in its own repo, separate from this API monorepo, and gets its types by running codegen against the BFF's published GraphQL schema. It is one Next.js app. Module federation is ruled out: it solves multi-team independent releases, which this project does not have, and fits the App Router poorly. React Router v7 and Remix 3 were considered and dropped.

## Consequences

- The map component is the long pole and gets its own milestone.
- Martin is the one new server-side piece in this repo. Per-user or private data stays on GraphQL, because tiles are public and cacheable.
- Until the deploy phase (ADR-0009: everything stays local), Martin also serves the basemap. It reads a Chicago extract of a pinned Protomaps daily build from a local PMTiles file that `task basemap` downloads. `task up` works without it. Uploading the basemap to Cloudflare R2, and pointing the map config at it, happens in Phase 9.
