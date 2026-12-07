package testdb

import (
	"context"
	"testing"
)

var db *DB

func TestMain(m *testing.M) { Main(m, &db) }

func TestHarnessAppliesCoreMigrations(t *testing.T) {
	var name, timezone string
	err := db.Pool.QueryRow(context.Background(),
		`SELECT name, timezone FROM metros WHERE slug = 'chicago'`).Scan(&name, &timezone)
	if err != nil {
		t.Fatal(err)
	}
	if name != "Chicago" || timezone != "America/Chicago" {
		t.Errorf("got %q %q", name, timezone)
	}
}

func TestFlywayVersionMatchesCorePin(t *testing.T) {
	root, err := repoRoot()
	if err != nil {
		t.Fatal(err)
	}
	v, err := FlywayVersion(root)
	if err != nil {
		t.Fatal(err)
	}
	if v == "" || v[0] < '1' {
		t.Errorf("version = %q", v)
	}
}
