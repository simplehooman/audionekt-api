package source

import (
	"testing"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testdb"
)

var db *testdb.DB

func TestMain(m *testing.M) { testdb.Main(m, &db) }
