package delivery

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
	"github.com/redis/go-redis/v9"
)

// Channel is the Redis channel for userID's pushes.
func Channel(userID string) string { return "user:" + userID }

// Publisher publishes a message on a Redis channel; *redis.Client implements it.
type Publisher interface {
	// Publish sends message on channel and reports how many subscribers received it.
	Publish(ctx context.Context, channel string, message any) *redis.IntCmd
}

// Consumer takes notification.created events off Queue and publishes each to its
// recipient's Redis channel. An event is acked only once Redis accepted it; one that fails
// validation is rejected to DeadLetterQueue. Events for users with no open connection
// reach no subscriber and are dropped: those users read notifications through GraphQL.
type Consumer struct {
	// URL is the amqp:// URL of RabbitMQ.
	URL string
	// Prefetch is how many unacked events this instance holds at once; 0 means 32.
	Prefetch int
	// Redis receives the pushes.
	Redis Publisher
	// Log receives consumer progress and failures.
	Log *slog.Logger
	// RetryDelay is the wait before reconnecting after a failure; 0 means 2s.
	RetryDelay time.Duration
}

// Declare declares the exchange, Queue bound to RoutingKey, and its dead-letter queue.
func Declare(ch *amqp.Channel) error {
	if err := ch.ExchangeDeclare(Exchange, "topic", true, false, false, false, nil); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(DeadLetterQueue, true, false, false, false, nil); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(Queue, true, false, false, false, amqp.Table{
		"x-dead-letter-exchange":    "",
		"x-dead-letter-routing-key": DeadLetterQueue,
	}); err != nil {
		return err
	}
	return ch.QueueBind(Queue, RoutingKey, Exchange, false, nil)
}

// Run consumes until ctx is cancelled, reconnecting after failures. Unacked events go
// back to the queue when a connection ends.
func (c *Consumer) Run(ctx context.Context) {
	delay := c.RetryDelay
	if delay <= 0 {
		delay = 2 * time.Second
	}
	for {
		err := c.consume(ctx)
		if ctx.Err() != nil {
			return
		}
		c.Log.Warn("notification consumer stopped; reconnecting", "error", err, "retry_in", delay.String())
		select {
		case <-ctx.Done():
			return
		case <-time.After(delay):
		}
	}
}

func (c *Consumer) consume(ctx context.Context) error {
	conn, err := amqp.DialConfig(c.URL, amqp.Config{
		Dial:       amqp.DefaultDial(10 * time.Second),
		Properties: amqp.Table{"connection_name": "realtime"},
	})
	if err != nil {
		return fmt.Errorf("connect to RabbitMQ: %w", err)
	}
	defer func() { _ = conn.Close() }()
	closed := conn.NotifyClose(make(chan *amqp.Error, 1))
	ch, err := conn.Channel()
	if err != nil {
		return err
	}
	if err := Declare(ch); err != nil {
		return fmt.Errorf("declare queues: %w", err)
	}
	prefetch := c.Prefetch
	if prefetch <= 0 {
		prefetch = 32
	}
	if err := ch.Qos(prefetch, 0, false); err != nil {
		return err
	}
	deliveries, err := ch.ConsumeWithContext(ctx, Queue, "", false, false, false, false, nil)
	if err != nil {
		return err
	}
	c.Log.Info("consuming notifications", "queue", Queue)
	for {
		select {
		case <-ctx.Done():
			return nil
		case e := <-closed:
			if e != nil {
				return e
			}
			return errors.New("connection closed")
		case d, ok := <-deliveries:
			if !ok {
				return errors.New("delivery channel closed")
			}
			if err := c.handle(ctx, d); err != nil {
				return err
			}
		}
	}
}

func (c *Consumer) handle(ctx context.Context, d amqp.Delivery) error {
	userID, msg, err := Parse(d.Body)
	if err != nil {
		c.Log.Warn("invalid notification event; dead-lettered", "event_id", eventID(d), "error", err)
		return d.Nack(false, false)
	}
	b, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	pctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	n, err := c.Redis.Publish(pctx, Channel(userID), b).Result()
	cancel()
	if err != nil {
		_ = d.Nack(false, true)
		return fmt.Errorf("publish to Redis: %w", err)
	}
	if n == 0 {
		c.Log.Debug("recipient not connected; notification dropped", "event_id", eventID(d), "notification_id", msg.ID)
	}
	return d.Ack(false)
}

// eventID is the event's ID for logs: the AMQP message ID, else the envelope's id.
func eventID(d amqp.Delivery) string {
	if d.MessageId != "" {
		return d.MessageId
	}
	var e struct {
		ID string `json:"id"`
	}
	_ = json.Unmarshal(d.Body, &e)
	return e.ID
}
