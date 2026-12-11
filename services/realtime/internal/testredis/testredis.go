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

// Main is for TestMain: it starts Redis, points *client at it, runs the tests and cleans up.
//
//	var rdb *redis.Client
//	func TestMain(m *testing.M) { testredis.Main(m, &rdb) }
func Main(m *testing.M, client **redis.Client) {
	ctx := context.Background()
	c, err := tcredis.Run(ctx, Image)
	if err != nil {
		fmt.Fprintln(os.Stderr, "testredis:", err)
		os.Exit(1)
	}
	uri, err := c.ConnectionString(ctx)
	if err != nil {
		fmt.Fprintln(os.Stderr, "testredis:", err)
		_ = c.Terminate(ctx)
		os.Exit(1)
	}
	opts, err := redis.ParseURL(uri)
	if err != nil {
		fmt.Fprintln(os.Stderr, "testredis:", err)
		_ = c.Terminate(ctx)
		os.Exit(1)
	}
	*client = redis.NewClient(opts)
	code := m.Run()
	_ = (*client).Close()
	_ = c.Terminate(ctx)
	os.Exit(code)
}
