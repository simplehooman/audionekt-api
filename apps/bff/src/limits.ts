import type { ApolloServerPlugin } from "@apollo/server";
import {
  GraphQLError,
  Kind,
  valueFromASTUntyped,
  visit,
  type ASTVisitor,
  type FragmentDefinitionNode,
  type SelectionSetNode,
  type ValidationContext,
} from "graphql";

export const MAX_DEPTH = 8;
export const MAX_FIRST = 200;

/**
 * Rejects operations nested deeper than `max` fields. Introspection fields (`__schema`,
 * `__typename`, …) don't count, so Sandbox keeps working.
 */
export function depthLimit(max = MAX_DEPTH): (context: ValidationContext) => ASTVisitor {
  return (context) => {
    const fragments = new Map<string, FragmentDefinitionNode>();
    for (const definition of context.getDocument().definitions) {
      if (definition.kind === Kind.FRAGMENT_DEFINITION) fragments.set(definition.name.value, definition);
    }
    const depth = (selectionSet: SelectionSetNode | undefined, seen: ReadonlySet<string>): number => {
      let deepest = 0;
      for (const selection of selectionSet?.selections ?? []) {
        let current: number;
        if (selection.kind === Kind.FIELD) {
          if (selection.name.value.startsWith("__")) continue;
          current = 1 + depth(selection.selectionSet, seen);
        } else if (selection.kind === Kind.INLINE_FRAGMENT) {
          current = depth(selection.selectionSet, seen);
        } else {
          const name = selection.name.value;
          const fragment = fragments.get(name);
          if (fragment === undefined || seen.has(name)) continue;
          current = depth(fragment.selectionSet, new Set([...seen, name]));
        }
        deepest = Math.max(deepest, current);
      }
      return deepest;
    };
    return {
      OperationDefinition(node) {
        const found = depth(node.selectionSet, new Set());
        if (found > max) {
          context.reportError(
            new GraphQLError(`Query depth ${found} exceeds the maximum of ${max}`, { nodes: [node] }),
          );
        }
      },
    };
  };
}

/** Rejects any `first` argument outside 0..max, whether written inline or passed as a variable. */
export function firstLimit<TContext extends object>(max = MAX_FIRST): ApolloServerPlugin<TContext> {
  return {
    async requestDidStart() {
      return {
        async didResolveOperation({ operation, request }) {
          if (!operation) return;
          const variables: Record<string, unknown> = {};
          for (const definition of operation.variableDefinitions ?? []) {
            if (definition.defaultValue) {
              variables[definition.variable.name.value] = valueFromASTUntyped(definition.defaultValue);
            }
          }
          Object.assign(variables, request.variables ?? {});
          visit(operation, {
            Argument(node) {
              if (node.name.value !== "first") return;
              const value = valueFromASTUntyped(node.value, variables);
              if (typeof value === "number" && (value < 0 || value > max)) {
                throw new GraphQLError(`first must be between 0 and ${max}, got ${value}`, {
                  nodes: [node],
                  extensions: { code: "BAD_USER_INPUT", http: { status: 400 } },
                });
              }
            },
          });
        },
      };
    },
  };
}
