// Package auth validates WebSocket handshakes' session cookies against the core API.
package auth

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"time"
)

// ErrUnauthenticated means the core API rejected the session (missing, expired or invalid).
var ErrUnauthenticated = errors.New("unauthenticated")

// User is the signed-in user behind a session, as reported by the core API's GET /me.
type User struct {
	// ID is the user's stable UUID.
	ID string `json:"id"`
	// Handle is the user's public handle, used only in logs.
	Handle string `json:"handle"`
}

// Client checks sessions by calling the core API's GET /me with the session cookie.
type Client struct {
	// baseURL is the core API base URL without a trailing slash.
	baseURL string
	// cookieName is the session cookie's name.
	cookieName string
	// http sends requests to the core API.
	http *http.Client
}

// New returns a Client for the core API at baseURL. A nil httpClient uses a 5-second timeout.
func New(baseURL, cookieName string, httpClient *http.Client) *Client {
	if httpClient == nil {
		httpClient = &http.Client{Timeout: 5 * time.Second}
	}
	return &Client{baseURL: baseURL, cookieName: cookieName, http: httpClient}
}

// Authenticate returns the user owning session, ErrUnauthenticated if the core API answers
// 401, or another error when the core API is unreachable or misbehaves.
func (c *Client) Authenticate(ctx context.Context, session string) (User, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+"/me", nil)
	if err != nil {
		return User{}, err
	}
	// A request cookie: Secure/HttpOnly/SameSite are response-only attributes.
	req.Header.Set("Cookie", c.cookieName+"="+session)
	req.Header.Set("X-Audionekt-Client", "bff")
	req.Header.Set("Accept", "application/json")
	resp, err := c.http.Do(req)
	if err != nil {
		return User{}, fmt.Errorf("core api /me: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	switch {
	case resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden:
		return User{}, ErrUnauthenticated
	case resp.StatusCode != http.StatusOK:
		return User{}, fmt.Errorf("core api /me: %s", resp.Status)
	}
	var u User
	if err := json.NewDecoder(resp.Body).Decode(&u); err != nil {
		return User{}, fmt.Errorf("core api /me: %w", err)
	}
	if u.ID == "" {
		return User{}, errors.New("core api /me: response has no id")
	}
	return u, nil
}
