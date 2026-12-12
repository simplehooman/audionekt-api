// Package delivery pushes notifications to users' sockets on any realtime instance
// (ADR-0005). A Consumer takes notification.created events off a work queue shared by
// every instance and publishes them to the Redis channel user:<user id>; each instance's
// Subscriber listens on the channels of its connected users and writes to their sockets.
package delivery

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"time"

	"github.com/google/uuid"

	"github.com/simplehooman/audionekt-api/services/realtime/internal/hub"
)

// RabbitMQ names (ADR-0005).
const (
	// Exchange is the topic exchange every event is published on.
	Exchange = "audionekt.events"
	// RoutingKey is the event type this service consumes.
	RoutingKey = "notification.created"
	// Queue is the work queue shared by every realtime instance.
	Queue = "realtime.notifications"
	// DeadLetterQueue receives events that fail validation.
	DeadLetterQueue = "realtime.notifications.dlq"
)

// Envelope is a notification.created v1 event (packages/contracts/events).
type Envelope struct {
	// ID is the event ID.
	ID string `json:"id"`
	// Type is always "notification.created".
	Type string `json:"type"`
	// Version is always 1.
	Version int `json:"version"`
	// OccurredAt is when the notification was created (RFC 3339).
	OccurredAt string `json:"occurred_at"`
	// Producer is the publishing service.
	Producer string `json:"producer"`
	// Data is the notification.
	Data *NotificationCreated `json:"data"`
}

// NotificationCreated is the data of notification.created v1.
type NotificationCreated struct {
	// NotificationID is the stored notification's ID.
	NotificationID string `json:"notification_id"`
	// UserID is the recipient.
	UserID string `json:"user_id"`
	// Kind is the notification kind, e.g. "friend_requested"; unknown kinds are delivered too.
	Kind string `json:"kind"`
	// CreatedAt is when the notification was stored (RFC 3339).
	CreatedAt string `json:"created_at"`
	// Summary holds IDs and safe display fields only.
	Summary *Summary `json:"summary"`
}

// Summary is a notification's display summary. Absent fields are nil.
type Summary struct {
	// ActorID is the user who caused the notification.
	ActorID *string `json:"actor_id,omitempty"`
	// ActorHandle is that user's public handle.
	ActorHandle *string `json:"actor_handle,omitempty"`
	// ShowID is the show the notification is about.
	ShowID *string `json:"show_id,omitempty"`
	// ShowName is that show's public name.
	ShowName *string `json:"show_name,omitempty"`
}

// Push is the data of the "notification" WebSocket message.
type Push struct {
	// Kind is the notification kind.
	Kind string `json:"kind"`
	// CreatedAt is when the notification was stored (RFC 3339).
	CreatedAt string `json:"created_at"`
	// Summary is the notification's display summary, as the core API published it.
	Summary *Summary `json:"summary"`
}

var kindPattern = regexp.MustCompile(`^[a-z]+(_[a-z]+)*$`)

// Parse validates a notification.created v1 event against its schema and returns the
// recipient and the WebSocket message for them: type "notification", the notification's
// ID (stable across redeliveries, so clients can dedupe on it) and a Push.
func Parse(body []byte) (string, hub.Message, error) {
	var e Envelope
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&e); err != nil {
		return "", hub.Message{}, fmt.Errorf("decode: %w", err)
	}
	if dec.More() {
		return "", hub.Message{}, errors.New("trailing data after the event")
	}
	if err := e.validate(); err != nil {
		return "", hub.Message{}, err
	}
	d := e.Data
	return d.UserID, hub.Message{Type: "notification", ID: d.NotificationID, Data: Push{Kind: d.Kind, CreatedAt: d.CreatedAt, Summary: d.Summary}}, nil
}

func (e Envelope) validate() error {
	var errs []error
	check := func(ok bool, format string, args ...any) {
		if !ok {
			errs = append(errs, fmt.Errorf(format, args...))
		}
	}
	check(isUUID(e.ID), "id: want a UUID")
	check(e.Type == RoutingKey, "type: want %s, got %q", RoutingKey, e.Type)
	check(e.Version == 1, "version: want 1, got %d", e.Version)
	check(isTime(e.OccurredAt), "occurred_at: want an RFC 3339 time")
	check(e.Producer == "core-api" || e.Producer == "ingestion", "producer: unknown %q", e.Producer)
	if e.Data == nil {
		return errors.Join(append(errs, errors.New("data: missing"))...)
	}
	d := e.Data
	check(isUUID(d.NotificationID), "data.notification_id: want a UUID")
	check(isUUID(d.UserID), "data.user_id: want a UUID")
	check(kindPattern.MatchString(d.Kind), "data.kind: want snake_case, got %q", d.Kind)
	check(isTime(d.CreatedAt), "data.created_at: want an RFC 3339 time")
	if s := d.Summary; s == nil {
		check(false, "data.summary: missing")
	} else {
		check(s.ActorID == nil || isUUID(*s.ActorID), "data.summary.actor_id: want a UUID")
		check(s.ShowID == nil || isUUID(*s.ShowID), "data.summary.show_id: want a UUID")
		check(s.ActorHandle == nil || *s.ActorHandle != "", "data.summary.actor_handle: empty")
		check(s.ShowName == nil || *s.ShowName != "", "data.summary.show_name: empty")
	}
	return errors.Join(errs...)
}

func isUUID(s string) bool {
	_, err := uuid.Parse(s)
	return err == nil && len(s) == 36
}

func isTime(s string) bool {
	_, err := time.Parse(time.RFC3339Nano, s)
	return err == nil
}
