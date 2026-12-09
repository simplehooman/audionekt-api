import type { Config } from "./config.js";
import type { CoreApi } from "./coreApi.js";
import type { Logger } from "./logger.js";

/** Per-request resolver context. */
export interface Context {
  requestId: string;
  log: Logger;
  coreApi: CoreApi;
  config: Config;
}
