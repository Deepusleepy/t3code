// Dev helper for the perf-compose spike: boots one seeded showcase environment and prints a pairing URL.
import NodeProcess from "node:process";
import {
  issuePairingCredential,
  startShowcaseEnvironments,
} from "../mobile-showcase.ts";
import { SHOWCASE_ENVIRONMENTS } from "../mobile-showcase-environment.ts";

const rootDir = NodeProcess.argv[2] ?? "/tmp/perf-compose-env";
const host = NodeProcess.argv[3] ?? "127.0.0.1";
const servers: Array<{ kill: () => void }> = [];
const [env] = await startShowcaseEnvironments(rootDir, (s) => servers.push(s), [SHOWCASE_ENVIRONMENTS[0]]);
const credential = await issuePairingCredential(env!.baseDir);
console.log(JSON.stringify({ port: env!.port, environmentId: env!.environmentId, credential, url: `http://${host}:${env!.port}/#token=${credential}` }));
NodeProcess.on("SIGTERM", () => { for (const s of servers) s.kill(); NodeProcess.exit(0); });
setInterval(() => {}, 1 << 30);
