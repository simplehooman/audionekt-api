package auth

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

func fakeCore(t *testing.T, status int, body string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/me" || r.Header.Get("X-Audionekt-Client") != "bff" {
			t.Errorf("unexpected request %s %v", r.URL.Path, r.Header)
		}
		if c, err := r.Cookie("SESSION"); err != nil || c.Value != "tok" {
			t.Errorf("missing session cookie: %v", err)
		}
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestAuthenticate(t *testing.T) {
	ctx := context.Background()
	ok := fakeCore(t, http.StatusOK, `{"id":"u1","handle":"arun","display_name":"Arun"}`)
	u, err := New(ok.URL, "SESSION", nil).Authenticate(ctx, "tok")
	if err != nil || u.ID != "u1" || u.Handle != "arun" {
		t.Fatalf("got %+v, %v", u, err)
	}

	unauth := fakeCore(t, http.StatusUnauthorized, `{}`)
	if _, err := New(unauth.URL, "SESSION", nil).Authenticate(ctx, "tok"); !errors.Is(err, ErrUnauthenticated) {
		t.Fatalf("want ErrUnauthenticated, got %v", err)
	}

	for _, srv := range []*httptest.Server{
		fakeCore(t, http.StatusInternalServerError, ``),
		fakeCore(t, http.StatusOK, `not json`),
		fakeCore(t, http.StatusOK, `{"handle":"x"}`),
	} {
		_, err := New(srv.URL, "SESSION", nil).Authenticate(ctx, "tok")
		if err == nil || errors.Is(err, ErrUnauthenticated) {
			t.Fatalf("want upstream error, got %v", err)
		}
	}

	if _, err := New("http://127.0.0.1:1", "SESSION", nil).Authenticate(ctx, "tok"); err == nil {
		t.Fatal("want connection error")
	}
}
