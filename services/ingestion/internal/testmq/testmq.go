// Package testmq starts RabbitMQ for tests with Testcontainers, using the image
// docker-compose.yml runs.
package testmq

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"testing"

	amqp "github.com/rabbitmq/amqp091-go"
	"github.com/testcontainers/testcontainers-go/modules/rabbitmq"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testdb"
)

// Exchange is the topic exchange consumers bind to.
const Exchange = "audionekt.events"

// Broker is a disposable RabbitMQ.
type Broker struct {
	// URL is the amqp:// URL reachable from the test process.
	URL string
	// container is the running RabbitMQ container.
	container *rabbitmq.RabbitMQContainer
}

var composeImage = regexp.MustCompile(`(?m)^\s+image:\s*(rabbitmq:\S+)\s*$`)

// Image is the RabbitMQ image docker-compose.yml runs.
func Image() (string, error) {
	root, err := testdb.RepoRoot()
	if err != nil {
		return "", err
	}
	b, err := os.ReadFile(filepath.Join(root, "docker-compose.yml")) //nolint:gosec // fixed path under the repo root
	if err != nil {
		return "", err
	}
	m := composeImage.FindSubmatch(b)
	if m == nil {
		return "", errors.New("no rabbitmq image in docker-compose.yml")
	}
	return string(m[1]), nil
}

// Start starts the broker.
func Start(ctx context.Context) (*Broker, error) {
	img, err := Image()
	if err != nil {
		return nil, err
	}
	c, err := rabbitmq.Run(ctx, img)
	if err != nil {
		if c != nil {
			_ = c.Terminate(context.Background())
		}
		return nil, err
	}
	url, err := c.AmqpURL(ctx)
	if err != nil {
		_ = c.Terminate(context.Background())
		return nil, err
	}
	return &Broker{URL: url, container: c}, nil
}

// Close stops the broker.
func (b *Broker) Close() { _ = b.container.Terminate(context.Background()) }

// Consume binds an exclusive queue to Exchange for routing keys and returns its deliveries.
// The queue goes away when the test ends.
func (b *Broker) Consume(t testing.TB, keys ...string) <-chan amqp.Delivery {
	t.Helper()
	conn, err := amqp.Dial(b.URL)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	ch, err := conn.Channel()
	if err != nil {
		t.Fatal(err)
	}
	if err := ch.ExchangeDeclare(Exchange, "topic", true, false, false, false, nil); err != nil {
		t.Fatal(err)
	}
	q, err := ch.QueueDeclare("", false, true, true, false, nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, key := range keys {
		if err := ch.QueueBind(q.Name, key, Exchange, false, nil); err != nil {
			t.Fatal(err)
		}
	}
	deliveries, err := ch.Consume(q.Name, "", true, true, false, false, nil)
	if err != nil {
		t.Fatal(err)
	}
	return deliveries
}
