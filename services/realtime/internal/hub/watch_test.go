package hub

import (
	"strings"
	"sync"
	"testing"
)

// recorder records watcher calls.
type recorder struct {
	// mu guards calls.
	mu sync.Mutex
	// calls are "+user" for Online and "-user" for Offline, in order.
	calls []string
}

func (r *recorder) Online(u string)  { r.mu.Lock(); r.calls = append(r.calls, "+"+u); r.mu.Unlock() }
func (r *recorder) Offline(u string) { r.mu.Lock(); r.calls = append(r.calls, "-"+u); r.mu.Unlock() }

func TestWatcherSeesFirstAndLastConnectionPerUser(t *testing.T) {
	h := New()
	rec := &recorder{}
	h.SetWatcher(rec)
	a1, a2, b := &Conn{userID: "a"}, &Conn{userID: "a"}, &Conn{userID: "b"}
	for _, c := range []*Conn{a1, a2, b} {
		if !h.register(c) {
			t.Fatal("register refused")
		}
	}
	h.unregister(a1)
	h.unregister(b)
	h.unregister(a2)
	if got := strings.Join(rec.calls, " "); got != "+a +b -b -a" {
		t.Errorf("watcher calls = %q", got)
	}
}

func TestSendRawReachesEveryConnectionOfTheUser(t *testing.T) {
	h := New()
	mk := func(user string) *Conn {
		c := &Conn{userID: user, send: make(chan []byte, 1), done: make(chan struct{})}
		h.register(c)
		return c
	}
	a1, a2, b := mk("a"), mk("a"), mk("b")
	if n := h.SendRaw("a", []byte(`{}`)); n != 2 {
		t.Errorf("SendRaw reached %d connections, want 2", n)
	}
	if len(a1.send) != 1 || len(a2.send) != 1 || len(b.send) != 0 {
		t.Errorf("queued a1=%d a2=%d b=%d", len(a1.send), len(a2.send), len(b.send))
	}
}
