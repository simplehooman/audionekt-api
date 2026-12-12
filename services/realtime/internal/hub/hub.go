// Package hub owns live WebSocket connections: the handshake, heartbeats, bounded send
// buffers and per-user fan-out within this instance.
package hub

import (
	"context"
	"encoding/json"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/google/uuid"
)

// Message is the envelope of every server-to-client WebSocket message.
type Message struct {
	// Type names the message, for example "hello" or "notification".
	Type string `json:"type"`
	// ID is a unique message ID clients can use to drop duplicates.
	ID string `json:"id"`
	// Data is the type-specific payload; always a JSON object.
	Data any `json:"data"`
}

// NewMessage returns a Message of the given type with a fresh ID.
func NewMessage(typ string, data any) Message {
	if data == nil {
		data = struct{}{}
	}
	return Message{Type: typ, ID: uuid.NewString(), Data: data}
}

// Hello is the data of the "hello" message sent once on connect.
type Hello struct {
	// ServerTime is the server's clock when the connection opened (RFC 3339, UTC).
	ServerTime time.Time `json:"server_time"`
	// ConnectionID identifies this connection in logs and presence.
	ConnectionID string `json:"connection_id"`
	// HeartbeatSeconds is how often the server pings; clients may use it to detect dead links.
	HeartbeatSeconds int `json:"heartbeat_seconds"`
}

// Watcher is told when a user's first connection on this instance opens and when their
// last one closes. Calls are made in order with the hub's lock held, so they must not block.
type Watcher interface {
	// Online reports that userID now has a connection on this instance.
	Online(userID string)
	// Offline reports that userID's last connection on this instance closed.
	Offline(userID string)
}

// Hub tracks this instance's open connections by user.
type Hub struct {
	// mu guards conns and watcher.
	mu sync.Mutex
	// watcher, if set, follows which users are connected.
	watcher Watcher
	// conns maps user ID to that user's open connections.
	conns map[string]map[*Conn]struct{}
	// closing is set once Shutdown starts; new connections are refused.
	closing bool
	// wg counts connections still being served.
	wg sync.WaitGroup
}

// New returns an empty Hub.
func New() *Hub {
	return &Hub{conns: map[string]map[*Conn]struct{}{}}
}

// SetWatcher sets w to follow which users are connected. Call it before serving.
func (h *Hub) SetWatcher(w Watcher) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.watcher = w
}

func (h *Hub) register(c *Conn) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing {
		return false
	}
	set := h.conns[c.userID]
	if set == nil {
		set = map[*Conn]struct{}{}
		h.conns[c.userID] = set
		if h.watcher != nil {
			h.watcher.Online(c.userID)
		}
	}
	set[c] = struct{}{}
	h.wg.Add(1)
	return true
}

func (h *Hub) unregister(c *Conn) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if set := h.conns[c.userID]; set != nil {
		delete(set, c)
		if len(set) == 0 {
			delete(h.conns, c.userID)
			if h.watcher != nil {
				h.watcher.Offline(c.userID)
			}
		}
	}
	h.wg.Done()
}

// Send queues m for every connection userID has on this instance and returns how many
// accepted it. Connections whose buffer is full are closed as slow consumers.
func (h *Hub) Send(userID string, m Message) int {
	b, err := json.Marshal(m)
	if err != nil {
		return 0
	}
	return h.SendRaw(userID, b)
}

// SendRaw is Send for a message that is already encoded.
func (h *Hub) SendRaw(userID string, b []byte) int {
	h.mu.Lock()
	targets := make([]*Conn, 0, len(h.conns[userID]))
	for c := range h.conns[userID] {
		targets = append(targets, c)
	}
	h.mu.Unlock()
	n := 0
	for _, c := range targets {
		if c.enqueue(b) {
			n++
		}
	}
	return n
}

// Closing reports whether Shutdown has started.
func (h *Hub) Closing() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.closing
}

// Count returns the number of open connections on this instance.
func (h *Hub) Count() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	n := 0
	for _, set := range h.conns {
		n += len(set)
	}
	return n
}

// Shutdown closes every connection with 1001 (going away), refuses new ones, and waits
// until all connections finish or ctx ends.
func (h *Hub) Shutdown(ctx context.Context) error {
	h.mu.Lock()
	h.closing = true
	for _, set := range h.conns {
		for c := range set {
			c.close(websocket.StatusGoingAway, "server shutting down")
		}
	}
	h.mu.Unlock()
	done := make(chan struct{})
	go func() {
		h.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}
