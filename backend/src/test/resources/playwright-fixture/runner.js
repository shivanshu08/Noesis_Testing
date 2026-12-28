// Stand-in for the real browser runner: waits, prints, then passes or fails as the scenario asks.
import { readFileSync } from 'node:fs';

const scenario = JSON.parse(readFileSync(process.argv[2], 'utf8'));
await new Promise(done => setTimeout(done, scenario.waitMs ?? 0));
console.log('Scenario output');
if (scenario.fail) {
  console.log('Error: expected failure');
  process.exitCode = 1;
}
