import type { Config } from "./config.ts";
import type { CoreApi } from "./coreApi.ts";
import type { Loaders } from "./loaders.ts";
import type { Logger } from "./logger.ts";

/** Per-request resolver context. */
export interface Context {
  /** Request correlation identifier propagated to logs and core API calls. */
  requestId: string;
  /** The client's IP, for rate limits. */
  ip: string;
  /** Child logger bound to this request's correlation id. */
  log: Logger;
  /** Carries the caller's session cookie and `X-Audionekt-Client: bff` on every call. */
  coreApi: CoreApi;
  /** Request-scoped DataLoaders. */
  loaders: Loaders;
  /** Loaded BFF runtime configuration. */
  config: Config;
}
