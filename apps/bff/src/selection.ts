import { Kind, type GraphQLResolveInfo, type SelectionSetNode } from "graphql";

/** Names of the subfields the field being resolved selects, including through fragments. */
export function selectedFields(info: GraphQLResolveInfo): Set<string> {
  const names = new Set<string>();
  const seen = new Set<string>();
  const collect = (selectionSet: SelectionSetNode | undefined): void => {
    for (const selection of selectionSet?.selections ?? []) {
      if (selection.kind === Kind.FIELD) names.add(selection.name.value);
      else if (selection.kind === Kind.INLINE_FRAGMENT) collect(selection.selectionSet);
      else if (!seen.has(selection.name.value)) {
        seen.add(selection.name.value);
        collect(info.fragments[selection.name.value]?.selectionSet);
      }
    }
  };
  for (const node of info.fieldNodes) collect(node.selectionSet);
  return names;
}

/** Whether the field being resolved selects `name` among its subfields. */
export function selects(info: GraphQLResolveInfo, name: string): boolean {
  return selectedFields(info).has(name);
}
