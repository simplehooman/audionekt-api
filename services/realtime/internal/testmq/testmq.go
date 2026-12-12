// Package testmq starts a disposable RabbitMQ for tests with Testcontainers, using the
// same image as docker-compose.yml.
package testmq

import (
	"context"

	"github.com/testcontainers/testcontainers-go/modules/rabbitmq"
)

// Image is the RabbitMQ image the tests run; keep in step with docker-compose.yml.
const Image = "rabbitmq:4.4-management"

// Start starts RabbitMQ and returns its amqp:// URL and a function that stops it.
func Start(ctx context.Context) (string, func(), error) {
	c, err := rabbitmq.Run(ctx, Image)
	if err != nil {
		if c != nil {
			_ = c.Terminate(context.Background())
		}
		return "", nil, err
	}
	stop := func() { _ = c.Terminate(context.Background()) }
	url, err := c.AmqpURL(ctx)
	if err != nil {
		stop()
		return "", nil, err
	}
	return url, stop, nil
}
