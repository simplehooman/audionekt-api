// Package presence records which users are connected, and through which connections, in Redis.
//
// Each user has a sorted set at realtime:presence:<user id> whose members are connection IDs
// scored by their expiry time (Unix milliseconds). Heartbeats push a connection's expiry
// forward; a connection whose instance died without cleaning up simply expires. The key
// itself also carries the TTL, so a user with no live connections leaves nothing behind.
package presence

import (
	"context"
	"strconv"
	"time"

	"github.com/redis/go-redis/v9"
)

// Store reads and writes presence in Redis.
type Store struct {
	// rdb is the Redis client.
	rdb redis.UniversalClient
	// ttl is how long a connection stays present without a heartbeat.
	ttl time.Duration
	// now returns the current time; replaced in tests.
	now func() time.Time
}

// New returns a Store whose entries expire ttl after their last heartbeat.
func New(rdb redis.UniversalClient, ttl time.Duration) *Store {
	return &Store{rdb: rdb, ttl: ttl, now: time.Now}
}

// Key is the Redis key holding userID's connection IDs.
func Key(userID string) string { return "realtime:presence:" + userID }

// Add marks connID as a live connection of userID.
func (s *Store) Add(ctx context.Context, userID, connID string) error {
	now := s.now()
	key := Key(userID)
	_, err := s.rdb.TxPipelined(ctx, func(p redis.Pipeliner) error {
		p.ZAdd(ctx, key, redis.Z{Score: float64(now.Add(s.ttl).UnixMilli()), Member: connID})
		p.ZRemRangeByScore(ctx, key, "-inf", strconv.FormatInt(now.UnixMilli(), 10))
		p.PExpire(ctx, key, s.ttl)
		return nil
	})
	return err
}

// Refresh extends connID's presence after a successful heartbeat.
func (s *Store) Refresh(ctx context.Context, userID, connID string) error {
	return s.Add(ctx, userID, connID)
}

// Remove deletes connID from userID's presence.
func (s *Store) Remove(ctx context.Context, userID, connID string) error {
	return s.rdb.ZRem(ctx, Key(userID), connID).Err()
}

// Connections lists userID's unexpired connection IDs.
func (s *Store) Connections(ctx context.Context, userID string) ([]string, error) {
	return s.rdb.ZRangeByScore(ctx, Key(userID), &redis.ZRangeBy{
		Min: "(" + strconv.FormatInt(s.now().UnixMilli(), 10),
		Max: "+inf",
	}).Result()
}

// Ping reports whether Redis is reachable.
func (s *Store) Ping(ctx context.Context) error {
	return s.rdb.Ping(ctx).Err()
}
