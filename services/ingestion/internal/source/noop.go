package source

import "context"

// Noop does nothing. It exists to exercise the run log and the CLI end to end.
type Noop struct{}

func (Noop) Name() string { return "noop" }

func (Noop) Sync(context.Context, Deps) (Counts, error) { return Counts{}, nil }

func init() { Register(Noop{}) }
