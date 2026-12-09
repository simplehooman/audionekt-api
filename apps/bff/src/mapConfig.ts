import type { Config } from "./config.js";
import type { MapConfig, TileSource } from "./generated/graphql.js";

const OSM = "© OpenStreetMap contributors";

/** Martin's sources; zoom ranges and data-layer attribution match the tiles.* functions (V7 migration). */
const LAYERS = [
  { id: "venues", minZoom: 10, maxZoom: 16, attribution: `${OSM}, Overture Maps Foundation` },
  { id: "places", minZoom: 10, maxZoom: 16, attribution: `${OSM}, Overture Maps Foundation` },
  { id: "neighborhoods", minZoom: 8, maxZoom: 16, attribution: "City of Chicago" },
] as const;

/** The Chicago extract `task basemap` downloads (zoom 0–15). */
const BASEMAP = { id: "basemap", minZoom: 0, maxZoom: 15, attribution: `Protomaps, ${OSM}` } as const;

export function mapConfig(config: Pick<Config, "martinPublicUrl" | "martinBasemap">): MapConfig {
  const source = (layer: Omit<TileSource, "tileJsonUrl">): TileSource => ({
    ...layer,
    tileJsonUrl: `${config.martinPublicUrl}/${layer.id}`,
  });
  return {
    basemap: config.martinBasemap ? source(BASEMAP) : null,
    layers: LAYERS.map(source),
  };
}
