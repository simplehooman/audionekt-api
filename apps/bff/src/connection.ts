/** A core API page as a GraphQL connection: `next_cursor` becomes `endCursor` / `hasNextPage`. */
export function connection<T>(page: { items: T[]; next_cursor?: string | null }) {
  const endCursor = page.next_cursor ?? null;
  return { nodes: page.items, pageInfo: { endCursor, hasNextPage: endCursor !== null } };
}

/** `first: 0` has nothing to ask the core API for, whose `limit` starts at 1. */
export function emptyConnection<T>() {
  return connection<T>({ items: [] });
}
