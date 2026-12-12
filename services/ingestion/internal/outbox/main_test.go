package outbox

import (
	"context"
	"fmt"
	"os"
	"testing"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testdb"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testmq"
)

var (
	db     *testdb.DB
	broker *testmq.Broker
)

func TestMain(m *testing.M) {
	ctx := context.Background()
	var err error
	if db, err = testdb.Start(ctx); err != nil {
		fmt.Fprintln(os.Stderr, "postgres:", err)
		os.Exit(1)
	}
	if broker, err = testmq.Start(ctx); err != nil {
		db.Close()
		fmt.Fprintln(os.Stderr, "rabbitmq:", err)
		os.Exit(1)
	}
	code := m.Run()
	broker.Close()
	db.Close()
	os.Exit(code)
}
