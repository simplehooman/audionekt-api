package delivery

import (
	"context"
	"log/slog"
	"strings"
	"sync"

	"github.com/redis/go-redis/v9"

	"github.com/simplehooman/audionekt-api/services/realtime/internal/hub"
)

// Subscriber keeps this instance subscribed to the Redis channels of its connected users
// and writes what arrives there to their sockets. It implements hub.Watcher.
type Subscriber struct {
	// ps is the instance's one pub/sub connection; go-redis resubscribes after reconnects.
	ps *redis.PubSub
	// hub delivers to sockets.
	hub *hub.Hub
	// log receives subscription failures.
	log *slog.Logger

	// mu guards pending.
	mu sync.Mutex
	// pending are subscription changes not yet sent to Redis, in order.
	pending []change
	// wake tells Run there are pending changes.
	wake chan struct{}
}

// change is a user coming online or going offline on this instance.
type change struct {
	// userID is the user.
	userID string
	// online is true to subscribe, false to unsubscribe.
	online bool
}

// NewSubscriber returns a Subscriber delivering to h. Pass it to h.SetWatcher and start Run.
func NewSubscriber(rdb *redis.Client, h *hub.Hub, log *slog.Logger) *Subscriber {
	return &Subscriber{ps: rdb.Subscribe(context.Background()), hub: h, log: log, wake: make(chan struct{}, 1)}
}

// Online implements hub.Watcher: it subscribes to userID's channel.
func (s *Subscriber) Online(userID string) { s.queue(change{userID: userID, online: true}) }

// Offline implements hub.Watcher: it unsubscribes from userID's channel.
func (s *Subscriber) Offline(userID string) { s.queue(change{userID: userID}) }

func (s *Subscriber) queue(c change) {
	s.mu.Lock()
	s.pending = append(s.pending, c)
	s.mu.Unlock()
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

// Run applies subscription changes and delivers messages until ctx is cancelled.
func (s *Subscriber) Run(ctx context.Context) {
	defer func() { _ = s.ps.Close() }()
	messages := s.ps.Channel()
	for {
		select {
		case <-ctx.Done():
			return
		case <-s.wake:
			s.apply(ctx)
		case m, ok := <-messages:
			if !ok {
				return
			}
			s.hub.SendRaw(strings.TrimPrefix(m.Channel, "user:"), []byte(m.Payload))
		}
	}
}

func (s *Subscriber) apply(ctx context.Context) {
	s.mu.Lock()
	batch := s.pending
	s.pending = nil
	s.mu.Unlock()
	for _, c := range batch {
		var err error
		if c.online {
			err = s.ps.Subscribe(ctx, Channel(c.userID))
		} else {
			err = s.ps.Unsubscribe(ctx, Channel(c.userID))
		}
		if err != nil && ctx.Err() == nil {
			s.log.Warn("redis subscription change failed", "user_id", c.userID, "online", c.online, "error", err)
		}
	}
}
