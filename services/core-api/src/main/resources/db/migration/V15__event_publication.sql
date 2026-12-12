-- Spring Modulith's event publication registry (JDBC, schema v2): the core API's transactional
-- outbox (ADR-0005). A row is written in the same transaction as the change that published the
-- event, once per listener (here: the RabbitMQ externalization). completion_date is set once it
-- was sent; Events.kt resubmits incomplete rows and deletes completed ones after a retention
-- period. Same DDL as the schema-postgresql.sql that ships with spring-modulith-events-jdbc 2.2.
CREATE TABLE event_publication
(
  id                     UUID NOT NULL,
  listener_id            TEXT NOT NULL,
  event_type             TEXT NOT NULL,
  serialized_event       TEXT NOT NULL,
  publication_date       TIMESTAMP WITH TIME ZONE NOT NULL,
  completion_date        TIMESTAMP WITH TIME ZONE,
  status                 TEXT,
  completion_attempts    INT,
  last_resubmission_date TIMESTAMP WITH TIME ZONE,
  PRIMARY KEY (id)
);
CREATE INDEX event_publication_serialized_event_hash_idx ON event_publication USING hash (serialized_event);
CREATE INDEX event_publication_by_completion_date_idx ON event_publication (completion_date);
