{{/* Martin's config file. ${VAR}s are Martin's own substitution, from the container's environment. */}}
{{- define "martin.configFile" -}}
listen_addresses: 0.0.0.0:{{ .Values.containerPort }}
# The Ingress routes /tiles here unchanged; TileJSON URLs carry the prefix too.
route_prefix: /tiles
web_ui: disable
cors:
  origin:
    {{- toYaml .Values.corsOrigins | nindent 8 }}
postgres:
  # tiles_reader can execute the tiles.* functions and read no table (V7 migration).
  connection_string: postgresql://tiles_reader:${TILES_DB_PASSWORD}@{{ .Values.postgres.host }}:{{ .Values.postgres.port }}/${POSTGRES_DB}?sslmode=disable
  auto_publish: false
  functions:
    venues:
      schema: tiles
      function: venues
    places:
      schema: tiles
      function: places
    neighborhoods:
      schema: tiles
      function: neighborhoods
pmtiles:
  paths:
    - /data
{{- end -}}
