# Ingestion conventions

Extends the root [AGENTS.md](../../AGENTS.md) for Go code under `services/ingestion`.

## Godoc on types

Document every Go type in `services/ingestion` (`struct`, `interface`, named and alias types) with:

- A concise godoc comment starting with the type name (`// TypeName ...`) explaining what the type represents.
- A concise one-line comment on each struct field and interface method.

Example:

```go
// PlaceRow is a normalized place record ready to upsert into Postgres.
type PlaceRow struct {
	// Source identifies the upstream provider (for example, "osm" or "overture").
	Source string
	// ExternalID is the provider's stable identifier for this place.
	ExternalID string
}
```
