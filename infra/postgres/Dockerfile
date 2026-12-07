# Postgres + PostGIS built on the official multi-arch postgres image.
# postgis/postgis publishes amd64 only, so we install PostGIS from the
# PGDG apt repo that the official image already configures (native arm64).
# Extensions are enabled by the core API's Flyway migrations, not here.
ARG PG_MAJOR=19
FROM postgres:${PG_MAJOR}-trixie

ARG PG_MAJOR
RUN apt-get update \
 && apt-get install -y --no-install-recommends "postgresql-${PG_MAJOR}-postgis-3" \
 && rm -rf /var/lib/apt/lists/*
