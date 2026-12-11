package presence

import (
	"context"
	"slices"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/testredis"
)

var rdb *redis.Client

func TestMain(m *testing.M) { testredis.Main(m, &rdb) }

func TestAddRefreshRemove(t *testing.T) {
	ctx := context.Background()
	now := time.Unix(1_800_000_000, 0)
	s := New(rdb, time.Minute)
	s.now = func() time.Time { return now }

	if err := s.Add(ctx, "u1", "c1"); err != nil {
		t.Fatal(err)
	}
	if err := s.Add(ctx, "u1", "c2"); err != nil {
		t.Fatal(err)
	}
	got, err := s.Connections(ctx, "u1")
	if err != nil || !slices.Equal(got, []string{"c1", "c2"}) {
		t.Fatalf("connections = %v, %v", got, err)
	}
	if ttl := rdb.PTTL(ctx, Key("u1")).Val(); ttl <= 0 || ttl > time.Minute {
		t.Fatalf("key ttl = %v", ttl)
	}

	// c2's heartbeat keeps it alive; c1 misses its heartbeats and expires.
	now = now.Add(45 * time.Second)
	if err := s.Refresh(ctx, "u1", "c2"); err != nil {
		t.Fatal(err)
	}
	now = now.Add(30 * time.Second)
	got, _ = s.Connections(ctx, "u1")
	if !slices.Equal(got, []string{"c2"}) {
		t.Fatalf("after expiry = %v", got)
	}
	if n := rdb.ZCard(ctx, Key("u1")).Val(); n != 2 {
		t.Fatalf("expired member pruned before next write: %d", n)
	}
	if err := s.Refresh(ctx, "u1", "c2"); err != nil {
		t.Fatal(err)
	}
	if n := rdb.ZCard(ctx, Key("u1")).Val(); n != 1 {
		t.Fatalf("expired member not pruned on write: %d", n)
	}

	if err := s.Remove(ctx, "u1", "c2"); err != nil {
		t.Fatal(err)
	}
	got, _ = s.Connections(ctx, "u1")
	if len(got) != 0 {
		t.Fatalf("after remove = %v", got)
	}
	if err := s.Ping(ctx); err != nil {
		t.Fatal(err)
	}
}
