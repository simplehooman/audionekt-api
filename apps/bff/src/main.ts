import { loadConfig } from "./config.ts";
import { createLogger } from "./logger.ts";
import { createBff } from "./server.ts";

const config = loadConfig();
const log = createLogger(config.logLevel);

try {
  const bff = await createBff({ config, log });
  const port = await bff.listen(config.port);
  log.info({ port, coreApiUrl: config.coreApiUrl, production: config.production }, "bff listening");

  let stopping = false;
  const shutdown = (signal: NodeJS.Signals) => {
    if (stopping) return;
    stopping = true;
    log.info({ signal }, "shutting down");
    bff.stop().then(
      () => process.exit(0),
      (error: unknown) => {
        log.error({ err: error }, "shutdown failed");
        process.exit(1);
      },
    );
  };
  process.on("SIGTERM", shutdown);
  process.on("SIGINT", shutdown);
} catch (error) {
  log.fatal({ err: error }, "bff failed to start");
  process.exit(1);
}
