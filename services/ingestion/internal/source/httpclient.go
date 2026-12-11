package source

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"sync/atomic"
	"time"

	"golang.org/x/time/rate"
)

// ErrBudgetExhausted is returned once a client has made its per-run call budget.
var ErrBudgetExhausted = errors.New("per-run call budget exhausted")

// HTTPClient is a polite client for upstream APIs: a client-side rate limit, a per-run
// call budget, and retries with exponential backoff on 429 and 5xx.
type HTTPClient struct {
	// HTTP is the underlying standard HTTP client; defaults to a 60s timeout client.
	HTTP *http.Client
	// Limiter throttles outgoing requests when non-nil.
	Limiter *rate.Limiter
	// Budget is the maximum number of requests (retries included); 0 means unlimited.
	Budget int
	// MaxAttempts per request, including the first. Defaults to 4.
	MaxAttempts int
	// BaseBackoff doubles after each failed attempt. Defaults to 1s.
	BaseBackoff time.Duration
	// UserAgent is sent in the User-Agent header when non-empty.
	UserAgent string

	// calls counts total HTTP attempts executed by this client.
	calls atomic.Int64
}

// Calls is the number of requests made so far.
func (c *HTTPClient) Calls() int { return int(c.calls.Load()) }

// StatusError is a non-retryable (or finally failed) HTTP response.
type StatusError struct {
	// Code is the HTTP status code returned by the upstream server.
	Code int
	// Body is the truncated response body returned with the error status.
	Body string
}

func (e *StatusError) Error() string { return fmt.Sprintf("HTTP %d: %s", e.Code, e.Body) }

// Do sends the request built by newReq (called once per attempt) and returns the body of
// the first 2xx response.
func (c *HTTPClient) Do(ctx context.Context, newReq func(context.Context) (*http.Request, error)) ([]byte, error) {
	attempts := c.MaxAttempts
	if attempts <= 0 {
		attempts = 4
	}
	backoff := c.BaseBackoff
	if backoff <= 0 {
		backoff = time.Second
	}
	httpc := c.HTTP
	if httpc == nil {
		httpc = &http.Client{Timeout: 60 * time.Second}
	}

	var lastErr error
	for attempt := 1; attempt <= attempts; attempt++ {
		if c.Budget > 0 && c.calls.Load() >= int64(c.Budget) {
			return nil, ErrBudgetExhausted
		}
		if c.Limiter != nil {
			if err := c.Limiter.Wait(ctx); err != nil {
				return nil, err
			}
		}
		req, err := newReq(ctx)
		if err != nil {
			return nil, err
		}
		if c.UserAgent != "" {
			req.Header.Set("User-Agent", c.UserAgent)
		}
		c.calls.Add(1)
		body, retryAfter, err := c.once(httpc, req)
		if err == nil {
			return body, nil
		}
		lastErr = err
		var se *StatusError
		if errors.As(err, &se) && se.Code != http.StatusTooManyRequests && se.Code < 500 {
			return nil, err
		}
		if attempt == attempts {
			break
		}
		wait := max(retryAfter, backoff)
		backoff *= 2
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(wait):
		}
	}
	return nil, fmt.Errorf("after %d attempts: %w", attempts, lastErr)
}

func (c *HTTPClient) once(httpc *http.Client, req *http.Request) ([]byte, time.Duration, error) {
	resp, err := httpc.Do(req)
	if err != nil {
		if req.Context().Err() != nil {
			return nil, 0, req.Context().Err()
		}
		// Network errors are retried like a 5xx.
		return nil, 0, &StatusError{Code: 599, Body: err.Error()}
	}
	defer func() { _ = resp.Body.Close() }()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 64<<20))
	if err != nil {
		return nil, 0, &StatusError{Code: 599, Body: err.Error()}
	}
	if resp.StatusCode/100 == 2 {
		return body, 0, nil
	}
	var retryAfter time.Duration
	if s, err := strconv.Atoi(resp.Header.Get("Retry-After")); err == nil && s > 0 {
		retryAfter = time.Duration(s) * time.Second
	}
	const maxBody = 512
	if len(body) > maxBody {
		body = body[:maxBody]
	}
	return nil, retryAfter, &StatusError{Code: resp.StatusCode, Body: string(body)}
}
