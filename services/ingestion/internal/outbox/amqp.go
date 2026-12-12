package outbox

import (
	"context"
	"fmt"
	"sync"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

// AMQP publishes to Exchange over one connection and one confirm-mode channel. It
// connects on first use and reconnects after a failure.
type AMQP struct {
	// URL is the amqp:// connection URL.
	URL string
	// Timeout bounds dialling and each publish's wait for its confirm; 0 means 10s.
	Timeout time.Duration

	// mu serialises publishes and (re)connects.
	mu sync.Mutex
	// conn is the open connection, or nil.
	conn *amqp.Connection
	// ch is the confirm-mode channel on conn, or nil.
	ch *amqp.Channel
}

// Publish implements Publisher: a persistent JSON message, confirmed by the broker.
func (a *AMQP) Publish(ctx context.Context, key, id string, body []byte) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if err := a.connect(); err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, a.timeout())
	defer cancel()
	confirm, err := a.ch.PublishWithDeferredConfirmWithContext(ctx, Exchange, key, false, false, amqp.Publishing{
		ContentType:  "application/json",
		DeliveryMode: amqp.Persistent,
		MessageId:    id,
		Type:         key,
		AppId:        Producer,
		Timestamp:    time.Now().UTC(),
		Body:         body,
	})
	if err != nil {
		a.close()
		return err
	}
	acked, err := confirm.WaitContext(ctx)
	if err != nil {
		a.close()
		return err
	}
	if !acked {
		return fmt.Errorf("broker did not confirm event %s", id)
	}
	return nil
}

// Close closes the connection, if open.
func (a *AMQP) Close() {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.close()
}

func (a *AMQP) timeout() time.Duration {
	if a.Timeout > 0 {
		return a.Timeout
	}
	return 10 * time.Second
}

func (a *AMQP) connect() error {
	if a.ch != nil && !a.ch.IsClosed() {
		return nil
	}
	a.close()
	conn, err := amqp.DialConfig(a.URL, amqp.Config{
		Dial:       amqp.DefaultDial(a.timeout()),
		Properties: amqp.Table{"connection_name": Producer},
	})
	if err != nil {
		return fmt.Errorf("connect to RabbitMQ: %w", err)
	}
	ch, err := conn.Channel()
	if err == nil {
		err = ch.Confirm(false)
	}
	if err == nil {
		err = ch.ExchangeDeclare(Exchange, "topic", true, false, false, false, nil)
	}
	if err != nil {
		_ = conn.Close()
		return fmt.Errorf("open RabbitMQ channel: %w", err)
	}
	a.conn, a.ch = conn, ch
	return nil
}

func (a *AMQP) close() {
	if a.conn != nil {
		_ = a.conn.Close()
	}
	a.conn, a.ch = nil, nil
}
