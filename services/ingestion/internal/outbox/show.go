package outbox

import "time"

// Show event types (packages/contracts/events/show.*.v1.json).
const (
	ShowCreatedType   = "show.created"
	ShowUpdatedType   = "show.updated"
	ShowCancelledType = "show.cancelled"
)

// ShowState is the part of a show whose changes are published.
type ShowState struct {
	// Status is shows.status.
	Status string
	// StartsAt is shows.starts_at.
	StartsAt time.Time
}

// Change is one field's value before and after an update.
type Change[T any] struct {
	// From is the value before the change.
	From T `json:"from"`
	// To is the value after the change.
	To T `json:"to"`
}

// ShowChanges lists the published fields that changed; unchanged fields are nil.
type ShowChanges struct {
	// Status is the status change, if any.
	Status *Change[string] `json:"status,omitempty"`
	// StartsAt is the start time change, if any.
	StartsAt *Change[time.Time] `json:"starts_at,omitempty"`
}

// ShowCreated is the data of show.created.
type ShowCreated struct {
	// ShowID is shows.id.
	ShowID string `json:"show_id"`
	// VenueID is shows.venue_id.
	VenueID *string `json:"venue_id"`
	// Source is shows.source.
	Source string `json:"source"`
	// Status is the show's status.
	Status string `json:"status"`
	// StartsAt is the show's start instant in UTC.
	StartsAt time.Time `json:"starts_at"`
}

// ShowChanged is the data of show.updated and show.cancelled.
type ShowChanged struct {
	// ShowID is shows.id.
	ShowID string `json:"show_id"`
	// VenueID is shows.venue_id.
	VenueID *string `json:"venue_id"`
	// Source is shows.source.
	Source string `json:"source"`
	// Changes are the fields that changed.
	Changes ShowChanges `json:"changes"`
}

// ShowEvent returns the event for a show upsert: show.created when there was no row
// (before is nil), show.cancelled when the status became cancelled, show.updated when the
// status or start time otherwise changed. ok is false when neither changed, so other edits
// (name, image, performers) publish nothing.
func ShowEvent(showID string, venueID *string, source string, before *ShowState, after ShowState) (eventType string, data any, ok bool) {
	if before == nil {
		return ShowCreatedType, ShowCreated{ShowID: showID, VenueID: venueID, Source: source, Status: after.Status, StartsAt: after.StartsAt.UTC()}, true
	}
	var changes ShowChanges
	if before.Status != after.Status {
		changes.Status = &Change[string]{From: before.Status, To: after.Status}
	}
	if !before.StartsAt.Equal(after.StartsAt) {
		changes.StartsAt = &Change[time.Time]{From: before.StartsAt.UTC(), To: after.StartsAt.UTC()}
	}
	changed := ShowChanged{ShowID: showID, VenueID: venueID, Source: source, Changes: changes}
	switch {
	case changes.Status != nil && after.Status == "cancelled":
		return ShowCancelledType, changed, true
	case changes.Status != nil || changes.StartsAt != nil:
		return ShowUpdatedType, changed, true
	default:
		return "", nil, false
	}
}
