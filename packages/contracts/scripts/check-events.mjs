// Validates the event schemas in events/ (ADR-0005): every schema compiles, no schema has a
// location field, every event schema has an example in events/examples/ that validates, and
// every file in events/invalid/ is rejected. Usage: node scripts/check-events.mjs [events dir]
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import Ajv2020 from "ajv/dist/2020.js";
import addFormats from "ajv-formats";

/** Field-name segments that would mean a schema carries a location. */
export const LOCATION_SEGMENTS = new Set([
  "location", "locations", "lat", "lng", "lon", "latitude", "longitude",
  "point", "points", "coordinates", "geo", "geom", "geometry",
]);

const SCHEMA_FILE = /^(?<type>[a-z_]+(?:\.[a-z_]+)*)\.v(?<version>\d+)\.json$/;
const INVALID_FILE = /^(?<schema>[a-z_]+(?:\.[a-z_]+)*\.v\d+)\.[a-z0-9-]+\.json$/;

const readJson = (path) => JSON.parse(readFileSync(path, "utf8"));
const jsonFiles = (dir) => readdirSync(dir).filter((f) => f.endsWith(".json")).sort();

/** Splits `startsAt`, `starts_at` or `starts-at` into lower-case segments. */
const segments = (name) => name.replace(/([a-z0-9])([A-Z])/g, "$1_$2").toLowerCase().split(/[^a-z0-9]+/);

/** Returns the JSON pointers of every field name in `schema` that looks like a location. */
export function locationFields(schema, pointer = "") {
  const found = [];
  const check = (name, at) => {
    if (segments(name).some((s) => LOCATION_SEGMENTS.has(s))) found.push(at);
  };
  if (Array.isArray(schema)) {
    schema.forEach((item, i) => found.push(...locationFields(item, `${pointer}/${i}`)));
  } else if (schema && typeof schema === "object") {
    for (const [key, value] of Object.entries(schema)) {
      const at = `${pointer}/${key}`;
      if (["properties", "patternProperties", "dependentRequired", "dependentSchemas"].includes(key) && value && typeof value === "object") {
        for (const name of Object.keys(value)) check(name, `${at}/${name}`);
      }
      if (key === "required" && Array.isArray(value)) value.forEach((name, i) => check(name, `${at}/${i}`));
      if (key === "propertyNames" || key === "const" || key === "enum" || key === "examples") continue;
      found.push(...locationFields(value, at));
    }
  }
  return found;
}

/** Checks an events directory and returns a list of problems (empty when everything passes). */
export function checkEvents(dir) {
  const problems = [];
  const ajv = new Ajv2020({ allErrors: true, strict: true });
  addFormats(ajv);
  const schemas = new Map();
  for (const file of jsonFiles(dir)) {
    const match = SCHEMA_FILE.exec(file);
    if (!match) {
      problems.push(`${file}: schema files are named <type>.v<version>.json`);
      continue;
    }
    const schema = readJson(join(dir, file));
    for (const at of locationFields(schema)) problems.push(`${file}: location field at ${at}`);
    schemas.set(file.slice(0, -".json".length), { ...match.groups, schema });
    try {
      ajv.addSchema(schema, file);
    } catch (error) {
      problems.push(`${file}: ${error.message}`);
    }
  }
  const validate = (name) => {
    try {
      return ajv.getSchema(`${name}.json`);
    } catch (error) {
      problems.push(`${name}.json: ${error.message}`);
      return undefined;
    }
  };
  const errorsOf = (fn) => ajv.errorsText(fn.errors, { dataVar: "event" });

  const examples = new Set(jsonFiles(join(dir, "examples")));
  for (const [name, { type, version }] of schemas) {
    if (type === "envelope") continue;
    const hasExample = examples.delete(`${name}.json`);
    const fn = validate(name);
    if (!fn) continue;
    if (!hasExample) {
      problems.push(`${name}.json: no example in examples/${name}.json`);
      continue;
    }
    const example = readJson(join(dir, "examples", `${name}.json`));
    if (!fn(example)) problems.push(`examples/${name}.json: ${errorsOf(fn)}`);
    if (example.type !== type || example.version !== Number(version)) {
      problems.push(`examples/${name}.json: type and version must be ${type} v${version}`);
    }
  }
  for (const orphan of examples) problems.push(`examples/${orphan}: no matching schema`);

  for (const file of jsonFiles(join(dir, "invalid"))) {
    const name = INVALID_FILE.exec(file)?.groups.schema;
    const fn = name && schemas.has(name) ? validate(name) : undefined;
    if (!fn) {
      problems.push(`invalid/${file}: name it <type>.v<version>.<case>.json after an existing schema`);
    } else if (fn(readJson(join(dir, "invalid", file)))) {
      problems.push(`invalid/${file}: expected ${name} to reject it, but it validates`);
    }
  }
  return problems;
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  const dir = process.argv[2] ?? "events";
  const problems = checkEvents(dir);
  for (const problem of problems) console.error(`${dir}/${problem}`);
  if (problems.length > 0) process.exit(1);
  console.log("Event schemas compile, carry no location fields, and every example validates");
}
