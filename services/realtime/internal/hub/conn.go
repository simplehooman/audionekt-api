package hub

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/google/uuid"
)

// Close reasons sent to clients.
const (
	reasonSlow      = "send buffer full"
	reasonHeartbeat = "heartbeat timeout"
	reasonReceive   = "clients may only send ping"
)

// Conn is one authenticated WebSocket connection.
type Conn struct {
	// id is the connection ID stored in presence.
	id string
	// userID is the authenticated user owning the connection.
	userID string
	// ws is the underlying WebSocket.
	ws *websocket.Conn
	// send queues encoded messages for the writer; bounded by Options.SendBuffer.
	send chan []byte
	// done is closed when the connection should shut down.
	done chan struct{}
	// once guards closing done and recording the close status.
	once sync.Once
	// code is the close status sent to the client.
	code websocket.StatusCode
	// reason is the close reason sent to the client.
	reason string
}

func (c *Conn) enqueue(b []byte) bool {
	select {
	case <-c.done:
		return false
	default:
	}
	select {
	case c.send <- b:
		return true
	default:
		c.close(websocket.StatusTryAgainLater, reasonSlow)
		return false
	}
}

func (c *Conn) close(code websocket.StatusCode, reason string) {
	c.once.Do(func() {
		c.code, c.reason = code, reason
		close(c.done)
	})
}

// Presence is the subset of presence.Store a connection needs.
type Presence interface {
	// Add marks connID as a live connection of userID.
	Add(ctx context.Context, userID, connID string) error
	// Refresh extends connID's presence after a heartbeat.
	Refresh(ctx context.Context, userID, connID string) error
	// Remove deletes connID from userID's presence.
	Remove(ctx context.Context, userID, connID string) error
}

// Options are per-connection limits.
type Options struct {
	// PingInterval is how often the server pings.
	PingInterval time.Duration
	// PongTimeout is how long a pong may take before the connection is closed.
	PongTimeout time.Duration
	// WriteTimeout bounds each write.
	WriteTimeout time.Duration
	// SendBuffer is the per-connection queue length.
	SendBuffer int
	// MaxMessageBytes is the largest message a client may send.
	MaxMessageBytes int64
}

// Serve runs ws for userID until it closes: it registers the connection, records presence,
// sends hello, answers app-level pings, heartbeats, and drains the send buffer.
func (h *Hub) Serve(ws *websocket.Conn, userID string, opts Options, pres Presence, log *slog.Logger, now func() time.Time) {
	c := &Conn{
		id:     uuid.NewString(),
		userID: userID,
		ws:     ws,
		send:   make(chan []byte, opts.SendBuffer),
		done:   make(chan struct{}),
	}
	log = log.With("conn_id", c.id, "user_id", userID)
	if !h.register(c) {
		_ = ws.Close(websocket.StatusGoingAway, "server shutting down")
		return
	}
	defer h.unregister(c)
	ws.SetReadLimit(opts.MaxMessageBytes)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if err := pres.Add(ctx, userID, c.id); err != nil {
		log.Warn("presence add failed", "error", err)
	}
	defer func() {
		rctx, rcancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer rcancel()
		if err := pres.Remove(rctx, userID, c.id); err != nil {
			log.Warn("presence remove failed", "error", err)
		}
	}()
	log.Info("connected")

	hello, _ := json.Marshal(NewMessage("hello", Hello{
		ServerTime:       now().UTC(),
		ConnectionID:     c.id,
		HeartbeatSeconds: int(opts.PingInterval / time.Second),
	}))
	c.enqueue(hello)

	var wg sync.WaitGroup
	wg.Go(func() { c.readLoop(ctx) })
	wg.Go(func() { c.heartbeat(ctx, opts, pres, log) })
	c.writeLoop(ctx, opts)

	// Close before cancelling ctx: cancelling a pending Read tears the socket down without
	// sending the close frame.
	var err error
	if c.reason == reasonHeartbeat {
		// The peer stopped answering; a close handshake would only wait for it to time out.
		err = ws.CloseNow()
	} else {
		err = ws.Close(c.code, c.reason)
	}
	cancel()
	wg.Wait()
	log.Info("disconnected", "code", int(c.code), "reason", c.reason, "close_error", errText(err))
}

// readLoop reads client frames. The library answers protocol pings itself; the only
// application message allowed is {"type":"ping"}, answered with a pong.
func (c *Conn) readLoop(ctx context.Context) {
	for {
		typ, data, err := c.ws.Read(ctx)
		if err != nil {
			if errors.Is(err, websocket.ErrMessageTooBig) {
				c.close(websocket.StatusMessageTooBig, "message too big")
			} else {
				c.close(websocket.StatusNormalClosure, "")
			}
			return
		}
		if typ != websocket.MessageText || !isPing(data) {
			c.close(websocket.StatusPolicyViolation, reasonReceive)
			return
		}
		pong, _ := json.Marshal(NewMessage("pong", nil))
		c.enqueue(pong)
	}
}

func isPing(data []byte) bool {
	var m struct {
		Type string `json:"type"`
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	return dec.Decode(&m) == nil && m.Type == "ping"
}

// heartbeat pings every PingInterval; a missing pong within PongTimeout is the read
// deadline and closes the connection. Each answered ping refreshes presence.
func (c *Conn) heartbeat(ctx context.Context, opts Options, pres Presence, log *slog.Logger) {
	t := time.NewTicker(opts.PingInterval)
	defer t.Stop()
	for {
		select {
		case <-c.done:
			return
		case <-ctx.Done():
			return
		case <-t.C:
			pctx, cancel := context.WithTimeout(ctx, opts.PongTimeout)
			err := c.ws.Ping(pctx)
			cancel()
			if err != nil {
				c.close(websocket.StatusPolicyViolation, reasonHeartbeat)
				return
			}
			if err := pres.Refresh(ctx, c.userID, c.id); err != nil {
				log.Warn("presence refresh failed", "error", err)
			}
		}
	}
}

func (c *Conn) writeLoop(ctx context.Context, opts Options) {
	for {
		select {
		case <-c.done:
			return
		case b := <-c.send:
			wctx, cancel := context.WithTimeout(ctx, opts.WriteTimeout)
			err := c.ws.Write(wctx, websocket.MessageText, b)
			cancel()
			if err != nil {
				c.close(websocket.StatusTryAgainLater, reasonSlow)
				return
			}
		}
	}
}

func errText(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}
