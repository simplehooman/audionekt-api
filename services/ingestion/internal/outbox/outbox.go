// Package outbox is ingestion's transactional outbox (ADR-0005). Events are written to
// ingestion_outbox in the same transaction as the change they describe; a Relay then
// publishes them to RabbitMQ in order, with publisher confirms.
package outbox

import (
	"context"
	"encoding/json"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgconn"
)

const (
	// Exchange is the topic exchange every event is published on.
	Exchange = "audionekt.events"
	// Producer is the envelope's producer for ingestion's events.
	Producer = "ingestion"
)

// Envelope is the P4-1 event envelope (packages/contracts/events/envelope.v1.json).
type Envelope struct {
	// ID is the unique event ID consumers deduplicate on.
	ID string `json:"id"`
	// Type is the event type, also the routing key (for example, "show.updated").
	Type string `json:"type"`
	// Version is the schema version of Data.
	Version int `json:"version"`
	// OccurredAt is when the change happened, in UTC.
	OccurredAt time.Time `json:"occurred_at"`
	// Producer is always "ingestion".
	Producer string `json:"producer"`
	// Data is the event-specific payload.
	Data any `json:"data"`
}

// Execer is the part of a pgx transaction Write needs.
type Execer interface {
	// Exec runs a statement in the transaction.
	Exec(ctx context.Context, sql string, args ...any) (pgconn.CommandTag, error)
}

// Write stores a version 1 event of eventType with data, in the caller's transaction, so it
// commits or rolls back with the change it describes.
func Write(ctx context.Context, tx Execer, eventType string, occurredAt time.Time, data any) error {
	env := Envelope{ID: uuid.NewString(), Type: eventType, Version: 1, OccurredAt: occurredAt.UTC(), Producer: Producer, Data: data}
	payload, err := json.Marshal(env)
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `INSERT INTO ingestion_outbox (id, type, payload) VALUES ($1, $2, $3)`, env.ID, eventType, payload)
	return err
}
