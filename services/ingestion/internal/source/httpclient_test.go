package source

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/time/rate"
)

func get(url string) func(context.Context) (*http.Request, error) {
	return func(ctx context.Context) (*http.Request, error) {
		return http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	}
}

func TestHTTPClientRetriesOn429And5xx(t *testing.T) {
	var n atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		switch n.Add(1) {
		case 1:
			w.WriteHeader(http.StatusTooManyRequests)
		case 2:
			w.WriteHeader(http.StatusBadGateway)
		default:
			_, _ = w.Write([]byte("ok"))
		}
	}))
	defer srv.Close()
	c := &HTTPClient{BaseBackoff: time.Millisecond}
	body, err := c.Do(t.Context(), get(srv.URL))
	if err != nil || string(body) != "ok" || c.Calls() != 3 {
		t.Fatalf("body=%q err=%v calls=%d", body, err, c.Calls())
	}
}

func TestHTTPClientDoesNotRetry4xx(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		http.Error(w, "bad key", http.StatusUnauthorized)
	}))
	defer srv.Close()
	c := &HTTPClient{BaseBackoff: time.Millisecond}
	_, err := c.Do(t.Context(), get(srv.URL))
	var se *StatusError
	if !errors.As(err, &se) || se.Code != http.StatusUnauthorized || c.Calls() != 1 {
		t.Fatalf("err=%v calls=%d", err, c.Calls())
	}
}

func TestHTTPClientGivesUpAfterMaxAttempts(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer srv.Close()
	c := &HTTPClient{BaseBackoff: time.Millisecond, MaxAttempts: 3}
	if _, err := c.Do(t.Context(), get(srv.URL)); err == nil || c.Calls() != 3 {
		t.Fatalf("err=%v calls=%d", err, c.Calls())
	}
}

func TestHTTPClientBudget(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("ok"))
	}))
	defer srv.Close()
	c := &HTTPClient{Budget: 2}
	for range 2 {
		if _, err := c.Do(t.Context(), get(srv.URL)); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := c.Do(t.Context(), get(srv.URL)); !errors.Is(err, ErrBudgetExhausted) {
		t.Fatalf("err = %v", err)
	}
}

func TestHTTPClientRateLimit(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("ok"))
	}))
	defer srv.Close()
	// 20 req/s, burst 1: 6 requests need at least 5 intervals of 50ms.
	c := &HTTPClient{Limiter: rate.NewLimiter(20, 1)}
	start := time.Now()
	for range 6 {
		if _, err := c.Do(t.Context(), get(srv.URL)); err != nil {
			t.Fatal(err)
		}
	}
	if elapsed := time.Since(start); elapsed < 240*time.Millisecond {
		t.Errorf("6 requests at 20/s took %v", elapsed)
	}
}
