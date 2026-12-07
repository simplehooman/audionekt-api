package source

import (
	"slices"
	"testing"
)

func TestLookupNoop(t *testing.T) {
	s, err := Lookup("noop")
	if err != nil {
		t.Fatal(err)
	}
	if s.Name() != "noop" {
		t.Errorf("Name() = %q", s.Name())
	}
	if !slices.Contains(Names(), "noop") {
		t.Errorf("Names() = %v", Names())
	}
}

func TestLookupUnknown(t *testing.T) {
	if _, err := Lookup("nope"); err == nil {
		t.Fatal("expected an error")
	}
}

func TestRegisterDuplicatePanics(t *testing.T) {
	defer func() {
		if recover() == nil {
			t.Fatal("expected a panic")
		}
	}()
	Register(Noop{})
}

func TestCountsAdd(t *testing.T) {
	c := Counts{Inserted: 1, Skipped: 2}
	c.Add(Counts{Inserted: 1, Updated: 3, Unchanged: 4, Skipped: 1})
	if c != (Counts{Inserted: 2, Updated: 3, Unchanged: 4, Skipped: 3}) {
		t.Errorf("got %+v", c)
	}
}
