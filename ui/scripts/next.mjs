// Runs the Next.js command line with its telemetry turned off. Next.js sends anonymous usage
// data to its maker unless told not to. Setting it here works the same on every system.
import { createRequire } from 'node:module';

process.env.NEXT_TELEMETRY_DISABLED = '1';

createRequire(import.meta.url)('next/dist/bin/next');
