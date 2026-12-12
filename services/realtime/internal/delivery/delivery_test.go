package delivery_test

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/google/uuid"
	amqp "github.com/rabbitmq/amqp091-go"
	"github.com/redis/go-redis/v9"

	"github.com/simplehooman/audionekt-api/services/realtime/internal/auth"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/config"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/delivery"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/hub"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/presence"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/server"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/testmq"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/testredis"
)

var (
	rdb     *redis.Client
	amqpURL string
)

func TestMain(m *testing.M) {
	ctx := context.Background()
	var stopRedis, stopMQ func()
	var err error
	if rdb, stopRedis, err = testredis.Start(ctx); err != nil {
		fmt.Fprintln(os.Stderr, "redis:", err)
		os.Exit(1)
	}
	if amqpURL, stopMQ, err = testmq.Start(ctx); err != nil {
		stopRedis()
		fmt.Fprintln(os.Stderr, "rabbitmq:", err)
		os.Exit(1)
	}
	code := m.Run()
	stopMQ()
	stopRedis()
	os.Exit(code)
}

const origin = "http://localhost:3000"

var quiet = slog.New(slog.NewJSONHandler(io.Discard, nil))

// instance is one realtime instance: hub, Redis subscriber, optional consumer and /ws.
type instance struct {
	// url is the instance's base URL.
	url string
	// stopConsumer stops the consumer and waits for it; nil without one.
	stopConsumer func()
}

// newInstance starts an instance. The fake core API accepts any session and returns it
// as the user ID. With consumer nil the instance doesn't consume.
func newInstance(t *testing.T, consumer *delivery.Consumer) *instance {
	t.Helper()
	core := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := r.Cookie("AUDIONEKT_SESSION")
		if err != nil {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_, _ = io.WriteString(w, `{"id":"`+c.Value+`","handle":"u"}`)
	}))
	t.Cleanup(core.Close)
	cfg := config.Config{
		CoreAPIURL: core.URL, SessionCookie: "AUDIONEKT_SESSION", AllowedOrigins: []string{origin},
		PingInterval: time.Hour, PongTimeout: time.Second, WriteTimeout: time.Second,
		SendBuffer: 8, MaxMessageBytes: 1024, PresenceTTL: time.Minute, ShutdownTimeout: 5 * time.Second,
	}
	h := hub.New()
	sub := delivery.NewSubscriber(rdb, h, quiet)
	h.SetWatcher(sub)
	ctx, cancel := context.WithCancel(context.Background())
	subDone := make(chan struct{})
	go func() { sub.Run(ctx); close(subDone) }()
	pres := presence.New(rdb, cfg.PresenceTTL)
	s := &server.Server{Config: cfg, Auth: auth.New(cfg.CoreAPIURL, cfg.SessionCookie, nil), Presence: pres, Redis: pres, Hub: h, Log: quiet}
	ts := httptest.NewServer(s.Handler())
	inst := &instance{url: ts.URL}
	if consumer != nil {
		inst.stopConsumer = runConsumer(consumer)
	}
	t.Cleanup(func() {
		if inst.stopConsumer != nil {
			inst.stopConsumer()
		}
		_ = h.Shutdown(context.Background())
		ts.Close()
		cancel()
		<-subDone
	})
	return inst
}

func runConsumer(c *delivery.Consumer) func() {
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { c.Run(ctx); close(done) }()
	var once bool
	return func() {
		if once {
			return
		}
		once = true
		cancel()
		<-done
	}
}

func consumer() *delivery.Consumer {
	return &delivery.Consumer{URL: amqpURL, Redis: rdb, Log: quiet, RetryDelay: 100 * time.Millisecond}
}

// connect opens /ws on inst as userID, reads hello, and waits until the instance is
// subscribed to the user's channel.
func connect(t *testing.T, inst *instance, userID string) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	h := http.Header{"Origin": {origin}, "Cookie": {"AUDIONEKT_SESSION=" + userID}}
	c, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(inst.url, "http")+"/ws", &websocket.DialOptions{HTTPHeader: h})
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.CloseNow() })
	if m := read(t, c); m.Type != "hello" {
		t.Fatalf("first message = %+v", m)
	}
	eventually(t, "subscription to "+delivery.Channel(userID), func() bool {
		n, err := rdb.PubSubNumSub(context.Background(), delivery.Channel(userID)).Result()
		return err == nil && n[delivery.Channel(userID)] >= 1
	})
	return c
}

// message is a WebSocket message as clients see it.
type message struct {
	// Type is the message type.
	Type string `json:"type"`
	// ID is the message ID.
	ID string `json:"id"`
	// Data is the payload.
	Data json.RawMessage `json:"data"`
}

func read(t *testing.T, c *websocket.Conn) message {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_, b, err := c.Read(ctx)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	var m message
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatal(err)
	}
	return m
}

func eventually(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// broker declares the queues, empties them, and returns a channel for publishing.
func broker(t *testing.T) *amqp.Channel {
	t.Helper()
	conn, err := amqp.Dial(amqpURL)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	ch, err := conn.Channel()
	if err != nil {
		t.Fatal(err)
	}
	if err := delivery.Declare(ch); err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{delivery.Queue, delivery.DeadLetterQueue} {
		if _, err := ch.QueuePurge(q, false); err != nil {
			t.Fatal(err)
		}
	}
	return ch
}

// ready is how many messages wait in queue q.
func ready(t *testing.T, ch *amqp.Channel, q string) int {
	t.Helper()
	info, err := ch.QueueDeclarePassive(q, true, false, false, false, nil)
	if err != nil {
		t.Fatal(err)
	}
	return info.Messages
}

func publish(t *testing.T, ch *amqp.Channel, body string) {
	t.Helper()
	if err := ch.PublishWithContext(t.Context(), delivery.Exchange, delivery.RoutingKey, false, false,
		amqp.Publishing{ContentType: "application/json", DeliveryMode: amqp.Persistent, Body: []byte(body)}); err != nil {
		t.Fatal(err)
	}
}

func event(userID, notificationID string) string {
	return fmt.Sprintf(`{"id":%q,"type":"notification.created","version":1,"occurred_at":"2026-12-12T16:00:00Z","producer":"core-api",
		"data":{"notification_id":%q,"user_id":%q,"kind":"friend_requested","created_at":"2026-12-12T16:00:00Z",
		"summary":{"actor_id":"11111111-2222-4333-8444-555555555555","actor_handle":"arun"}}}`, uuid.NewString(), notificationID, userID)
}

func TestUserOnInstanceAReceivesWhatInstanceBConsumed(t *testing.T) {
	ch := broker(t)
	a := newInstance(t, nil)
	b := newInstance(t, consumer())
	user := uuid.NewString()
	ws := connect(t, a, user)
	other := connect(t, a, uuid.NewString())

	notification := uuid.NewString()
	publish(t, ch, event(user, notification))
	m := read(t, ws)
	if m.Type != "notification" || m.ID != notification ||
		string(m.Data) != `{"kind":"friend_requested","created_at":"2026-12-12T16:00:00Z","summary":{"actor_id":"11111111-2222-4333-8444-555555555555","actor_handle":"arun"}}` {
		t.Errorf("message = %+v %s", m, m.Data)
	}

	// The other user gets nothing, and b's consumer acked it.
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	if _, b, err := other.Read(ctx); err == nil {
		t.Errorf("another user received %s", b)
	}
	b.stopConsumer()
	if n := ready(t, ch, delivery.Queue); n != 0 {
		t.Errorf("%d events back in the queue after the consumer stopped", n)
	}
}

func TestDuplicateDeliveryKeepsTheNotificationID(t *testing.T) {
	ch := broker(t)
	inst := newInstance(t, consumer())
	user := uuid.NewString()
	ws := connect(t, inst, user)
	notification := uuid.NewString()
	body := event(user, notification)
	publish(t, ch, body)
	publish(t, ch, body)
	if first, second := read(t, ws), read(t, ws); first.ID != notification || second.ID != notification {
		t.Errorf("ids = %s, %s; want %s twice (clients dedupe on it)", first.ID, second.ID, notification)
	}
}

func TestOfflineUsersEventIsAckedAndDropped(t *testing.T) {
	ch := broker(t)
	stop := runConsumer(consumer())
	publish(t, ch, event(uuid.NewString(), uuid.NewString()))
	time.Sleep(500 * time.Millisecond)
	stop()
	if q, dlq := ready(t, ch, delivery.Queue), ready(t, ch, delivery.DeadLetterQueue); q != 0 || dlq != 0 {
		t.Errorf("queue %d, dead letters %d; want both 0", q, dlq)
	}
}

func TestMalformedEventsGoToTheDeadLetterQueue(t *testing.T) {
	ch := broker(t)
	stop := runConsumer(consumer())
	defer stop()
	publish(t, ch, `not json`)
	publish(t, ch, strings.Replace(event(uuid.NewString(), uuid.NewString()), `"user_id"`, `"recipient"`, 1))
	publish(t, ch, strings.Replace(event("user-1", uuid.NewString()), "core-api", "bff", 1))
	eventually(t, "3 dead letters", func() bool { return ready(t, ch, delivery.DeadLetterQueue) == 3 })
	if n := ready(t, ch, delivery.Queue); n != 0 {
		t.Errorf("%d events left in the queue", n)
	}
}

func TestEventsStayQueuedWhileRedisIsDown(t *testing.T) {
	ch := broker(t)
	down := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", MaxRetries: -1, DialTimeout: 200 * time.Millisecond})
	defer func() { _ = down.Close() }()
	stop := runConsumer(&delivery.Consumer{URL: amqpURL, Redis: down, Log: quiet, RetryDelay: 100 * time.Millisecond})
	publish(t, ch, event(uuid.NewString(), uuid.NewString()))
	time.Sleep(time.Second)
	stop()
	if q, dlq := ready(t, ch, delivery.Queue), ready(t, ch, delivery.DeadLetterQueue); q != 1 || dlq != 0 {
		t.Fatalf("queue %d, dead letters %d; want the event still queued", q, dlq)
	}

	stop = runConsumer(consumer())
	defer stop()
	eventually(t, "the queue to drain", func() bool { return ready(t, ch, delivery.Queue) == 0 })
}

func TestConsumerReconnectsAfterTheBrokerDropsIt(t *testing.T) {
	ch := broker(t)
	inst := newInstance(t, consumer())
	user := uuid.NewString()
	ws := connect(t, inst, user)
	// Deleting the queue cancels the consumer; it must reconnect and redeclare.
	if _, err := ch.QueueDelete(delivery.Queue, false, false, false); err != nil {
		t.Fatal(err)
	}
	if err := delivery.Declare(ch); err != nil {
		t.Fatal(err)
	}
	notification := uuid.NewString()
	eventually(t, "the consumer to come back", func() bool {
		info, err := ch.QueueDeclarePassive(delivery.Queue, true, false, false, false, nil)
		return err == nil && info.Consumers == 1
	})
	publish(t, ch, event(user, notification))
	if m := read(t, ws); m.ID != notification {
		t.Errorf("message = %+v", m)
	}
}
