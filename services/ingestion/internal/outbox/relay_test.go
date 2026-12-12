package outbox

import (
	"context"
	"errors"
	"log/slog"
	"testing"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/eventschema"
)

func newRelay(p Publisher) *Relay {
	return &Relay{DB: db.Pool, Publisher: p, Log: slog.New(slog.DiscardHandler), Retention: 7 * 24 * time.Hour}
}

// writeShows writes n show.updated events in one transaction and returns their IDs in order.
func writeShows(t *testing.T, n int) []string {
	t.Helper()
	tx, err := db.Pool.Begin(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(t.Context()) }()
	for i := range n {
		typ, data, _ := ShowEvent(show, &venue, "ticketmaster", &ShowState{"scheduled", at}, ShowState{"scheduled", at.Add(time.Duration(i+1) * time.Minute)})
		if err := Write(t.Context(), tx, typ, at, data); err != nil {
			t.Fatal(err)
		}
	}
	if err := tx.Commit(t.Context()); err != nil {
		t.Fatal(err)
	}
	var ids []string
	rows, _ := db.Pool.Query(t.Context(), `SELECT id::text FROM ingestion_outbox WHERE published_at IS NULL ORDER BY created_at, id`)
	for rows.Next() {
		var id string
		_ = rows.Scan(&id)
		ids = append(ids, id)
	}
	rows.Close()
	return ids
}

func unpublished(t *testing.T) int {
	t.Helper()
	var n int
	if err := db.Pool.QueryRow(t.Context(), `SELECT count(*) FROM ingestion_outbox WHERE published_at IS NULL`).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

func receive(t *testing.T, deliveries <-chan amqp.Delivery, n int) []amqp.Delivery {
	t.Helper()
	var got []amqp.Delivery
	timeout := time.After(10 * time.Second)
	for len(got) < n {
		select {
		case d := <-deliveries:
			got = append(got, d)
		case <-timeout:
			t.Fatalf("received %d of %d messages", len(got), n)
		}
	}
	return got
}

func TestRelayPublishesInOrderWithConfirmsAndMarksRows(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	deliveries := broker.Consume(t, "show.*")
	ids := writeShows(t, 5)
	publisher := &AMQP{URL: broker.URL}
	defer publisher.Close()
	relay := newRelay(publisher)
	relay.Batch = 2 // three transactions

	n, err := relay.Flush(t.Context())
	if err != nil || n != 5 {
		t.Fatalf("Flush = %d, %v", n, err)
	}
	for i, d := range receive(t, deliveries, 5) {
		if d.MessageId != ids[i] || d.RoutingKey != "show.updated" || d.ContentType != "application/json" ||
			d.DeliveryMode != amqp.Persistent || d.AppId != "ingestion" {
			t.Errorf("message %d = id %s key %s type %s mode %d app %s; want id %s", i, d.MessageId, d.RoutingKey, d.ContentType, d.DeliveryMode, d.AppId, ids[i])
		}
		eventschema.Validate(t, d.Body)
	}
	if u := unpublished(t); u != 0 {
		t.Errorf("%d rows still unpublished", u)
	}
	if n, err := relay.Flush(t.Context()); n != 0 || err != nil {
		t.Errorf("second Flush = %d, %v; want nothing to publish", n, err)
	}
	select {
	case d := <-deliveries:
		t.Errorf("republished %s", d.MessageId)
	case <-time.After(300 * time.Millisecond):
	}
}

func TestRelayKeepsRowsWhileTheBrokerIsDown(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	ids := writeShows(t, 3)

	down := &AMQP{URL: "amqp://guest:guest@127.0.0.1:1/", Timeout: time.Second}
	n, err := newRelay(down).Flush(t.Context())
	if err == nil || n != 0 {
		t.Fatalf("Flush with the broker down = %d, %v; want an error", n, err)
	}
	if u := unpublished(t); u != 3 {
		t.Fatalf("%d rows unpublished, want 3", u)
	}

	deliveries := broker.Consume(t, "#")
	up := &AMQP{URL: broker.URL}
	defer up.Close()
	if n, err := newRelay(up).Flush(t.Context()); n != 3 || err != nil {
		t.Fatalf("Flush after recovery = %d, %v", n, err)
	}
	for i, d := range receive(t, deliveries, 3) {
		if d.MessageId != ids[i] {
			t.Errorf("message %d = %s, want %s", i, d.MessageId, ids[i])
		}
	}
}

// failAfter publishes through next until it has sent ok messages, then fails.
type failAfter struct {
	// next is the real publisher.
	next Publisher
	// ok is how many publishes succeed.
	ok int
}

func (f *failAfter) Publish(ctx context.Context, key, id string, body []byte) error {
	if f.ok == 0 {
		return errors.New("connection reset")
	}
	f.ok--
	return f.next.Publish(ctx, key, id, body)
}

func TestRelayMarksWhatWasConfirmedBeforeAFailure(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	ids := writeShows(t, 4)
	publisher := &AMQP{URL: broker.URL}
	defer publisher.Close()

	n, err := newRelay(&failAfter{next: publisher, ok: 2}).Flush(t.Context())
	if err == nil || n != 2 {
		t.Fatalf("Flush = %d, %v; want 2 and an error", n, err)
	}
	var left []string
	rows, _ := db.Pool.Query(t.Context(), `SELECT id::text FROM ingestion_outbox WHERE published_at IS NULL ORDER BY created_at, id`)
	for rows.Next() {
		var id string
		_ = rows.Scan(&id)
		left = append(left, id)
	}
	rows.Close()
	if len(left) != 2 || left[0] != ids[2] || left[1] != ids[3] {
		t.Errorf("unpublished = %v, want the last two of %v", left, ids)
	}
}

func TestRelaySkipsWhileAnotherRelayRuns(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	writeShows(t, 1)
	tx, err := db.Pool.Begin(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(t.Context()) }()
	if _, err := tx.Exec(t.Context(), `SELECT pg_advisory_xact_lock($1)`, relayLock); err != nil {
		t.Fatal(err)
	}
	publisher := &AMQP{URL: broker.URL}
	defer publisher.Close()
	if n, err := newRelay(publisher).Flush(t.Context()); n != 0 || err != nil {
		t.Errorf("Flush = %d, %v; want it to leave the rows to the lock holder", n, err)
	}
	if u := unpublished(t); u != 1 {
		t.Errorf("%d rows unpublished, want 1", u)
	}
}

func TestCleanupDeletesOldPublishedRows(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	writeShows(t, 4)
	if _, err := db.Pool.Exec(t.Context(), `
		WITH r AS (SELECT id, row_number() OVER (ORDER BY created_at, id) AS n FROM ingestion_outbox)
		UPDATE ingestion_outbox o SET
		    created_at = now() - interval '30 days',
		    published_at = CASE r.n WHEN 1 THEN now() - interval '8 days'
		                            WHEN 2 THEN now() - interval '6 days'
		                            WHEN 3 THEN now() - interval '1 minute' END
		FROM r WHERE o.id = r.id`); err != nil {
		t.Fatal(err)
	}
	n, err := newRelay(nil).Cleanup(t.Context())
	if err != nil || n != 1 {
		t.Fatalf("Cleanup = %d, %v; want 1", n, err)
	}
	var left, pending int
	_ = db.Pool.QueryRow(t.Context(), `SELECT count(*), count(*) FILTER (WHERE published_at IS NULL) FROM ingestion_outbox`).Scan(&left, &pending)
	if left != 3 || pending != 1 {
		t.Errorf("left %d rows (%d unpublished), want 3 (1)", left, pending)
	}
}

func TestRunRelaysUntilCancelled(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	deliveries := broker.Consume(t, "show.updated")
	publisher := &AMQP{URL: broker.URL}
	defer publisher.Close()
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() {
		newRelay(publisher).Run(ctx, 50*time.Millisecond)
		close(done)
	}()

	ids := writeShows(t, 1)
	if d := receive(t, deliveries, 1)[0]; d.MessageId != ids[0] {
		t.Errorf("message = %s, want %s", d.MessageId, ids[0])
	}
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not return after cancel")
	}
}

func TestDrainPublishesThenCleansUp(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	deliveries := broker.Consume(t, "show.updated")
	writeShows(t, 2)
	if _, err := db.Pool.Exec(t.Context(), `
		INSERT INTO ingestion_outbox (id, type, payload, created_at, published_at)
		VALUES (gen_random_uuid(), 'show.updated', '{}', now() - interval '30 days', now() - interval '8 days')`); err != nil {
		t.Fatal(err)
	}
	publisher := &AMQP{URL: broker.URL}
	defer publisher.Close()
	published, deleted, err := newRelay(publisher).Drain(t.Context())
	if err != nil || published != 2 || deleted != 1 {
		t.Fatalf("Drain = %d published, %d deleted, %v; want 2, 1", published, deleted, err)
	}
	receive(t, deliveries, 2)
	if n := unpublished(t); n != 0 {
		t.Errorf("%d rows left unpublished", n)
	}
}

func TestDrainCleansUpWhenTheBrokerIsDown(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	writeShows(t, 1)
	if _, err := db.Pool.Exec(t.Context(), `
		INSERT INTO ingestion_outbox (id, type, payload, created_at, published_at)
		VALUES (gen_random_uuid(), 'show.updated', '{}', now() - interval '30 days', now() - interval '8 days')`); err != nil {
		t.Fatal(err)
	}
	publisher := &AMQP{URL: "amqp://guest:guest@127.0.0.1:1/"}
	defer publisher.Close()
	published, deleted, err := newRelay(publisher).Drain(t.Context())
	if err == nil || published != 0 || deleted != 1 {
		t.Fatalf("Drain = %d published, %d deleted, %v; want 0, 1 and an error", published, deleted, err)
	}
	if n := unpublished(t); n != 1 {
		t.Errorf("%d rows unpublished, want 1", n)
	}
}
