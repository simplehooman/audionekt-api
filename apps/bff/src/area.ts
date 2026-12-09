import type { AreaInput } from "./generated/graphql.js";

/** The core API's area query parameters (`near`/`radius_m`, `bbox`, `neighborhood`/`metro`). */
export interface AreaQuery {
  near?: string;
  radius_m?: number;
  bbox?: string;
  neighborhood?: string;
  metro?: string;
}

/** Maps an `AreaInput` to core API parameters. `@oneOf` guarantees at most one kind is set. */
export function areaQuery(area: AreaInput | null | undefined): AreaQuery {
  if (area?.near) return { near: `${area.near.point.lat},${area.near.point.lng}`, radius_m: area.near.radiusM };
  if (area?.bbox) {
    const { minLng, minLat, maxLng, maxLat } = area.bbox;
    return { bbox: [minLng, minLat, maxLng, maxLat].join(",") };
  }
  if (area?.neighborhood) {
    const { slug, metro } = area.neighborhood;
    return metro ? { neighborhood: slug, metro } : { neighborhood: slug };
  }
  return {};
}
