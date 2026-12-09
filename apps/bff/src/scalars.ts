import { GraphQLError, GraphQLScalarType, Kind, valueFromASTUntyped, type ValueNode } from "graphql";

const DATE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})$/;
const DATE = /^\d{4}-\d{2}-\d{2}$/;

function validDate(value: string): boolean {
  const [year, month, day] = value.split("-").map(Number) as [number, number, number];
  const date = new Date(Date.UTC(year, month - 1, day));
  return date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day;
}

function dateTime(value: unknown): string {
  if (typeof value === "string" && DATE_TIME.test(value) && validDate(value.slice(0, 10))) return value;
  throw new GraphQLError(`DateTime must be an ISO-8601 date-time with an offset, got ${JSON.stringify(value)}`);
}

function date(value: unknown): string {
  if (typeof value === "string" && DATE.test(value) && validDate(value)) return value;
  throw new GraphQLError(`Date must be YYYY-MM-DD, got ${JSON.stringify(value)}`);
}

function stringLiteral(ast: ValueNode): unknown {
  return ast.kind === Kind.STRING ? ast.value : undefined;
}

/** The string as given, so the offset survives (never re-rendered in UTC or server time). */
export const DateTimeScalar = new GraphQLScalarType({
  name: "DateTime",
  serialize: dateTime,
  parseValue: dateTime,
  parseLiteral: (ast) => dateTime(stringLiteral(ast)),
});

export const DateScalar = new GraphQLScalarType({
  name: "Date",
  serialize: date,
  parseValue: date,
  parseLiteral: (ast) => date(stringLiteral(ast)),
});

export const GeoJSONScalar = new GraphQLScalarType({
  name: "GeoJSON",
  serialize: (value) => value,
  parseValue: (value) => value,
  parseLiteral: (ast, variables) => valueFromASTUntyped(ast, variables),
});
