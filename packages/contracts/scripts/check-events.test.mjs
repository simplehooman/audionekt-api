import assert from "node:assert/strict";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";
import { checkEvents, locationFields } from "./check-events.mjs";

const events = fileURLToPath(new URL("../events", import.meta.url));
const scratch = [];
after(() => scratch.forEach((dir) => rmSync(dir, { recursive: true, force: true })));

/** Copies the committed events directory so a test can break it. */
function copyEvents() {
  const dir = mkdtempSync(join(tmpdir(), "events-"));
  scratch.push(dir);
  cpSync(events, dir, { recursive: true });
  return dir;
}

const edit = (path, change) => {
  const json = JSON.parse(readFileSync(path, "utf8"));
  change(json);
  writeFileSync(path, JSON.stringify(json));
};

test("the committed event schemas, examples and invalid cases pass", () => {
  assert.deepEqual(checkEvents(events), []);
});

test("an example that breaks its schema fails", () => {
  const dir = copyEvents();
  edit(join(dir, "examples/show.updated.v1.json"), (event) => {
    event.data.changes = {};
  });
  const problems = checkEvents(dir);
  assert.equal(problems.length, 1);
  assert.match(problems[0], /^examples\/show\.updated\.v1\.json: .*fewer than 1 properties/);
});

test("an invalid case that validates fails", () => {
  const dir = copyEvents();
  writeFileSync(join(dir, "invalid/show.created.v1.actually-valid.json"), readFileSync(join(dir, "examples/show.created.v1.json")));
  assert.deepEqual(checkEvents(dir), ["invalid/show.created.v1.actually-valid.json: expected show.created.v1 to reject it, but it validates"]);
});

test("a schema without an example fails", () => {
  const dir = copyEvents();
  rmSync(join(dir, "examples/show.cancelled.v1.json"));
  assert.deepEqual(checkEvents(dir), ["show.cancelled.v1.json: no example in examples/show.cancelled.v1.json"]);
});

test("a schema with a location field fails", () => {
  const dir = copyEvents();
  edit(join(dir, "show.created.v1.json"), (schema) => {
    schema.properties.data.properties.venue_point = { type: "string" };
  });
  assert.ok(checkEvents(dir).includes("show.created.v1.json: location field at /properties/data/properties/venue_point"));
});

test("finds location-like field names in any naming style, and only field names", () => {
  const schema = {
    description: "never carries a location",
    properties: {
      location: {},
      startsAt: {},
      starts_at: {},
      nested: { type: "object", properties: { homeLat: {}, "venue-lng": {}, geoPoint: {}, relation: {} } },
    },
    required: ["latitude"],
    enum: ["point"],
  };
  assert.deepEqual(locationFields(schema), [
    "/properties/location",
    "/properties/nested/properties/homeLat",
    "/properties/nested/properties/venue-lng",
    "/properties/nested/properties/geoPoint",
    "/required/0",
  ]);
});
