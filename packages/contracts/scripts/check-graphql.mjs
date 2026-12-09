// Validates GraphQL SDL and requires a description on every type, field, argument,
// input field and enum value. Usage: node scripts/check-graphql.mjs <schema.graphql>...
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";
import {
  buildSchema,
  isEnumType,
  isInputObjectType,
  isInterfaceType,
  isIntrospectionType,
  isObjectType,
  isSpecifiedScalarType,
} from "graphql";

/** Returns the coordinates (e.g. `Query.place(id:)`) of everything without a description. */
export function undocumented(sdl) {
  const schema = buildSchema(sdl);
  const missing = [];
  const need = (described, coordinate) => {
    if (!described.description?.trim()) missing.push(coordinate);
  };
  for (const type of Object.values(schema.getTypeMap())) {
    if (isIntrospectionType(type) || isSpecifiedScalarType(type)) continue;
    need(type, type.name);
    if (isObjectType(type) || isInterfaceType(type)) {
      for (const field of Object.values(type.getFields())) {
        need(field, `${type.name}.${field.name}`);
        for (const arg of field.args) need(arg, `${type.name}.${field.name}(${arg.name}:)`);
      }
    } else if (isInputObjectType(type)) {
      for (const field of Object.values(type.getFields())) need(field, `${type.name}.${field.name}`);
    } else if (isEnumType(type)) {
      for (const value of type.getValues()) need(value, `${type.name}.${value.name}`);
    }
  }
  return missing;
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  let failed = false;
  for (const file of process.argv.slice(2)) {
    try {
      const missing = undocumented(readFileSync(file, "utf8"));
      for (const coordinate of missing) console.error(`${file}: ${coordinate} has no description`);
      failed ||= missing.length > 0;
    } catch (error) {
      console.error(`${file}: ${error.message}`);
      failed = true;
    }
  }
  if (failed) process.exit(1);
  console.log("GraphQL schema is valid and fully described");
}
