import type { Config } from "./config.js";
import type { CoreApi } from "./coreApi.js";
import type { Loaders } from "./loaders.js";
import type { Logger } from "./logger.js";

/** Per-request resolver context. */
export interface Context {
  /** Request correlation identifier propagated to logs and core API calls. */
  requestId: string;
  /** Child logger bound to this request's correlation id. */
  log: Logger;
  /** Typed core API client configured for this request. */
  coreApi: CoreApi;
  /** Request-scoped DataLoaders. */
  loaders: Loaders;
  /** Loaded BFF runtime configuration. */
  config: Config;
}
