import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { undocumented } from "./check-graphql.mjs";

test("the committed schema is valid and fully described", () => {
  const sdl = readFileSync(new URL("../graphql/schema.graphql", import.meta.url), "utf8");
  assert.deepEqual(undocumented(sdl), []);
});

test("reports every undescribed type, field, argument, input field and enum value", () => {
  const sdl = `
    "Q" type Query { "f" f(a: Int, "b" b: Int): E  g: Int }
    enum E { "x" X Y }
    input I { "x" x: Int y: Int }
    scalar S
  `;
  assert.deepEqual(undocumented(sdl).sort(), ["E", "E.Y", "I", "I.y", "Query.f(a:)", "Query.g", "S"]);
});

test("rejects invalid SDL", () => {
  assert.throws(() => undocumented(`"Q" type Query { "f" f: Missing }`), /Unknown type "Missing"/);
});

test("accepts @oneOf input objects", () => {
  assert.deepEqual(undocumented(`"Q" type Query { "f" f("a" a: A): Int } "A" input A @oneOf { "x" x: Int "y" y: Int }`), []);
});
