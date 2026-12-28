import fs from 'node:fs';
import { syncBuiltinESMExports } from 'node:module';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';

// The runner reads scenario JSON once, before the first step. A correction made while it is paused therefore has to
// replace the values it holds in memory. The framework's own loader resolves the old and the new files, and only
// values that differ are replaced, in every copy of the loaded data that the runner object holds. When a changed value
// cannot be found, nothing is touched and the scenario stays paused.

const isRecord = value => value instanceof Map || (value !== null && typeof value === 'object' && !Array.isArray(value));
const keysOf = value => value instanceof Map ? [...value.keys()] : Object.keys(value);
const has = (value, key) => value instanceof Map ? value.has(key) : Object.hasOwn(value, key);
const get = (value, key) => value instanceof Map ? value.get(key) : value[key];

// Windows paths differ in letter case between the loader and Manager.
const pathKey = path => process.platform === 'win32' ? resolve(path).toLowerCase() : resolve(path);

function put(container, key, change) {
  if (container instanceof Map) {
    if ('after' in change) container.set(key, change.after); else container.delete(key);
  } else if ('after' in change) container[key] = change.after;
  else delete container[key];
}

function loadWith(loadScenario, scenario, contents) {
  const read = fs.readFileSync;
  const { log, warn } = console;
  const target = process.env.NOESIS_TARGET;
  fs.readFileSync = function (file, ...args) {
    const content = typeof file === 'string' ? contents.get(pathKey(file)) : undefined;
    return content ?? read.call(this, file, ...args);
  };
  syncBuiltinESMExports();
  console.log = console.warn = () => {};
  if (process.env.STUDIO_TARGET) process.env.NOESIS_TARGET = process.env.STUDIO_TARGET;
  try {
    const { steps, ...loaded } = loadScenario(scenario, { requireTargetValues: true }) ?? {};
    return loaded;
  } finally {
    fs.readFileSync = read;
    syncBuiltinESMExports();
    Object.assign(console, { log, warn });
    if (target === undefined) delete process.env.NOESIS_TARGET; else process.env.NOESIS_TARGET = target;
  }
}

function changesBetween(before, after, path = []) {
  if (isDeepStrictEqual(before, after)) return [];
  if (isRecord(before) && isRecord(after)) {
    return [...new Set([...keysOf(before), ...keysOf(after)])].flatMap(key => {
      if (!has(before, key)) return [{ path: [...path, key], after: get(after, key) }];
      if (!has(after, key)) return [{ path: [...path, key], before: get(before, key) }];
      return changesBetween(get(before, key), get(after, key), [...path, key]);
    });
  }
  return [{ path, before, after }];
}

function recordsHeldBy(runner) {
  const found = [];
  const seen = new Set([runner, runner.mainSteps]);
  const waiting = [[runner, 0]];
  while (waiting.length && seen.size < 50000) {
    const [holder, depth] = waiting.shift();
    const values = Array.isArray(holder) ? holder : keysOf(holder).map(key => get(holder, key));
    for (const value of values) {
      if (value === null || typeof value !== 'object' || seen.has(value)) continue;
      seen.add(value);
      // Browser objects are live connections, not scenario data.
      if (ArrayBuffer.isView(value) || value instanceof Promise || '_connection' in value || '_channel' in value) continue;
      if (isRecord(value)) found.push(value);
      if (depth < 8) waiting.push([value, depth + 1]);
    }
  }
  return found;
}

function holdsOldValue(record, key, change) {
  return 'before' in change ? has(record, key) && isDeepStrictEqual(get(record, key), change.before) : !has(record, key);
}

/** Every place where the record is a copy of the loaded data, or of one of its sections, that contains the change. */
function placesFor(record, before, change) {
  const places = [];
  for (let level = 0; level < change.path.length; level++) {
    const section = change.path.slice(0, level).reduce((value, key) => get(value, key), before);
    const expected = keysOf(section);
    const equal = expected.filter(key => has(record, key) && isDeepStrictEqual(get(record, key), get(section, key))).length;
    // Two matching neighbours tell a copy of this section apart from an unrelated object that uses the same name.
    const sameSection = expected.every(key => has(record, key))
      && (equal >= 2 || expected.length < 2 && level > 0 && keysOf(record).length === expected.length);
    if (!sameSection) continue;
    const parents = change.path.slice(level, -1);
    const holder = parents.reduce((value, key) => isRecord(value) && has(value, key) ? get(value, key) : undefined, record);
    const key = change.path.at(-1);
    if (isRecord(holder) && holdsOldValue(holder, key, change)) places.push([holder, key]);
  }
  for (let from = 0; from < change.path.length - 1; from++) {
    const flat = change.path.slice(from).join('.');
    if ('before' in change && has(record, flat) && isDeepStrictEqual(get(record, flat), change.before)) places.push([record, flat]);
  }
  return places;
}

function rejected(names) {
  return Object.assign(new Error('The running browser has already read the JSON, and Manager could not replace: ' + names.join(', ')
    + '. Put the value in the pending YAML step, or continue with the data that is already loaded.'), { reason: 'data' });
}

export async function replaceLoadedData(runner, scenario, source, data) {
  const { loadScenario } = await import(pathToFileURL(join(dirname(process.env.STUDIO_RUNNER_PATH), 'data-loader.js')).href);
  const contents = version => new Map([[pathKey(scenario), source], ...data.map(file => [pathKey(file.path), file[version]])]);
  let before, after;
  try {
    before = loadWith(loadScenario, scenario, contents('before'));
    after = loadWith(loadScenario, scenario, contents('after'));
  } catch {
    throw Object.assign(new Error('The changed JSON could not be loaded. Check the file, then resume again.'), { reason: 'data' });
  }
  const changes = changesBetween(before, after);
  const records = recordsHeldBy(runner);
  const plan = changes.map(change => ({ change, name: change.path.join('.'), places: records.flatMap(record => placesFor(record, before, change)) }));
  const missing = plan.filter(item => !item.places.length || item.places.some(([holder]) => !(holder instanceof Map) && Object.isFrozen(holder)));
  // JSON that the loader does not pass on cannot affect the run, but the person expects it to.
  if (!changes.length && data.some(file => !isDeepStrictEqual(JSON.parse(file.before), JSON.parse(file.after)))) {
    throw rejected(data.map(file => file.path.replaceAll('\\', '/').split('/').at(-1)));
  }
  if (missing.length) throw rejected(missing.map(item => item.name));
  for (const { change, places } of plan) for (const [holder, key] of places) put(holder, key, change);
  return plan.map(item => item.name);
}
