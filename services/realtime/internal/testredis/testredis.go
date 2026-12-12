// Package testredis starts a disposable Redis for tests with Testcontainers, using the
// same image as docker-compose.yml.
package testredis

import (
	"context"
	"fmt"
	"os"
	"testing"

	"github.com/redis/go-redis/v9"
	tcredis "github.com/testcontainers/testcontainers-go/modules/redis"
)

// Image is the Redis image the tests run; keep in step with docker-compose.yml.
const Image = "redis:8.8-alpine"

// Start starts Redis and returns a client for it and a function that stops it.
func Start(ctx context.Context) (*redis.Client, func(), error) {
	c, err := tcredis.Run(ctx, Image)
	if err != nil {
		return nil, nil, err
	}
	stop := func() { _ = c.Terminate(context.Background()) }
	uri, err := c.ConnectionString(ctx)
	if err != nil {
		stop()
		return nil, nil, err
	}
	opts, err := redis.ParseURL(uri)
	if err != nil {
		stop()
		return nil, nil, err
	}
	client := redis.NewClient(opts)
	return client, func() { _ = client.Close(); stop() }, nil
}

// Main is for TestMain: it starts Redis, points *client at it, runs the tests and cleans up.
//
//	var rdb *redis.Client
//	func TestMain(m *testing.M) { testredis.Main(m, &rdb) }
func Main(m *testing.M, client **redis.Client) {
	c, stop, err := Start(context.Background())
	if err != nil {
		fmt.Fprintln(os.Stderr, "testredis:", err)
		os.Exit(1)
	}
	*client = c
	code := m.Run()
	stop()
	os.Exit(code)
}
