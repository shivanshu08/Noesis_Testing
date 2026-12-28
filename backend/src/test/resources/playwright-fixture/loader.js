import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import yaml from 'js-yaml';

export function loadScenario(file) {
  const { dataFiles = [], ...scenario } = yaml.load(readFileSync(file, 'utf8'));
  const data = Object.assign({}, ...dataFiles.map(name => JSON.parse(readFileSync(resolve(dirname(file), name), 'utf8'))));
  return { ...scenario, data };
}
