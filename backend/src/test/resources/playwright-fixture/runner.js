// Stand-in for the real browser runner. It has the same step loop, so Manager attaches its pause control as it does there.
import { mkdirSync, writeFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { loadScenario } from './data-loader.js';

export class YamlTestRunner {
  currentExecutionPhase = 'steps';
  #privateData;

  async run(config) {
    this.mainSteps = config.steps;
    this.testCaseTotal = config.steps.length;
    // One scenario keeps its data out of reach, like a runner that Manager does not know.
    if (config.keepsDataPrivate) this.#privateData = config.data;
    else this.variables = { startedBy: 'fixture', ...config.data };
    for (let index = 0; index < this.mainSteps.length; index++) await this.runStep(this.mainSteps[index], '', index, {});
  }

  async runStep(step) {
    await sleep(step.waitMs ?? 0);
    const data = this.#privateData ?? this.variables;
    const say = (step.say ?? 'done').replace(/\$\{([\w.]+)\}/g, (_, path) => path.split('.').reduce((value, key) => value?.[key], data));
    console.log(`Step ${step.name}: ${say}`);
    if (step.fail) throw new Error('expected failure');
  }
}

const currentModulePath = import.meta.url;
const config = loadScenario(process.argv[2]);
try {
  await new YamlTestRunner().run(config);
} catch (error) {
  console.log('Error: ' + error.message);
  process.exitCode = 1;
}
const evidence = `evidence/run-${process.pid}`;
mkdirSync(evidence, { recursive: true });
writeFileSync(evidence + '/report.html', '<p>Report of ' + process.argv[2] + '</p>');
writeFileSync(evidence + '/report.pdf', '%PDF-1.4 ' + process.argv[2]);
console.log('Evidence: ' + evidence);
