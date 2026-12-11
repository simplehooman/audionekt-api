import { describe, expect, it } from "vitest";
import { Kind } from "graphql";
import { DateScalar, DateTimeScalar, GeoJSONScalar } from "../src/scalars.ts";

describe("DateTime", () => {
  it("keeps the offset it was given", () => {
    expect(DateTimeScalar.serialize("2030-01-14T20:00:00-06:00")).toBe("2030-01-14T20:00:00-06:00");
    expect(DateTimeScalar.serialize("2030-01-15T02:00:00.5Z")).toBe("2030-01-15T02:00:00.5Z");
    expect(DateTimeScalar.parseLiteral({ kind: Kind.STRING, value: "2030-01-14T20:00:00+01:00" })).toBe(
      "2030-01-14T20:00:00+01:00",
    );
  });

  it.each(["2030-01-14T20:00:00", "2030-01-14", "2030-02-30T20:00:00Z", 1700000000, null])("rejects %s", (value) => {
    expect(() => DateTimeScalar.parseValue(value)).toThrow("DateTime must be");
  });
});

describe("Date", () => {
  it("is YYYY-MM-DD", () => {
    expect(DateScalar.serialize("2030-01-14")).toBe("2030-01-14");
    expect(DateScalar.parseLiteral({ kind: Kind.STRING, value: "2028-02-29" })).toBe("2028-02-29");
  });

  it.each(["2030-1-14", "2030-02-30", "2030-01-14T00:00:00Z", 20300114])("rejects %s", (value) => {
    expect(() => DateScalar.parseValue(value)).toThrow("Date must be YYYY-MM-DD");
  });
});

describe("GeoJSON", () => {
  it("passes objects through", () => {
    const polygon = { type: "Polygon", coordinates: [[[0, 0], [1, 0], [1, 1], [0, 0]]] };
    expect(GeoJSONScalar.serialize(polygon)).toBe(polygon);
  });
});
