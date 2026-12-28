import fs from 'node:fs';
import { createRequire, syncBuiltinESMExports } from 'node:module';
import { dirname, isAbsolute, relative, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const request = JSON.parse(fs.readFileSync(0, 'utf8'));
const root = process.cwd();
const runtime = resolve(root, 'dist/src/runtime/data-loader.js');
const yaml = createRequire(runtime)('js-yaml');
const read = fs.readFileSync;
const draftPath = request.draft.path ? resolve(request.draft.path) : '';
if (draftPath) {
  fs.readFileSync = function (file, ...args) {
    if (typeof file === 'string' && resolve(file) === draftPath) return request.draft.content;
    return read.call(this, file, ...args);
  };
  syncBuiltinESMExports();
}

// The same loader as execution, without importing or starting the browser runner.
console.log = console.warn = () => {};
const { loadScenario } = await import(pathToFileURL(runtime).href);
const baseEnvironment = { ...process.env };
const yamlRoot = fs.realpathSync(resolve(root, 'yaml-tests'));
const issues = [];
const uniqueIssues = new Set();
let scriptId;

function issue(file, message, line) {
  const name = relative(root, file).replaceAll('\\', '/');
  const key = JSON.stringify([scriptId, name, message, line]);
  if (uniqueIssues.has(key)) return;
  uniqueIssues.add(key);
  issues.push({ scriptId, file: name, message, ...(line ? { line } : {}) });
}

function below(base, path) {
  const rel = relative(base, path);
  return rel !== '..' && !rel.startsWith('../') && !rel.startsWith('..\\') && !isAbsolute(rel);
}

function localFile(path, base = yamlRoot) {
  try {
    const real = fs.realpathSync(path);
    return below(base, real) && fs.statSync(real).isFile();
  } catch {
    return false;
  }
}

function lineOf(source, token) {
  const offset = source.indexOf(token);
  return offset >= 0 ? source.slice(0, offset).split('\n').length : undefined;
}

function inspect(file, seen, stack, primary) {
  if (stack.has(file)) {
    issue(file, 'Circular runScript reference.');
    return;
  }
  if (seen.has(file)) return;
  seen.add(file);
  stack.add(file);
  const startIssues = issues.length;
  try {
    const source = fs.readFileSync(file, 'utf8');
    let document;
    try { document = yaml.load(source); }
    catch (error) {
      issue(file, error.reason || 'Invalid YAML.', error.mark && error.mark.line + 1);
      return;
    }
    if (!document || !Array.isArray(document.steps) || document.steps.some(step => !step || typeof step !== 'object' || Array.isArray(step))) {
      issue(file, 'Expected a steps list containing YAML mappings.', lineOf(source, 'steps:'));
      return;
    }
    if (document.dataFiles !== undefined && !Array.isArray(document.dataFiles)) {
      issue(file, 'dataFiles must be a list of JSON file paths.', lineOf(source, 'dataFiles:'));
    }
    for (const ref of Array.isArray(document.dataFiles) ? document.dataFiles : []) {
      if (typeof ref !== 'string' || !localFile(resolve(dirname(file), ref))) {
        issue(file, typeof ref === 'string' ? 'Missing or unavailable data file: ' + ref : 'Expected a data file path.', typeof ref === 'string' && lineOf(source, ref));
      }
    }
    let loaded;
    if (issues.length === startIssues) {
      try { loaded = loadScenario(file, { requireTargetValues: primary }); }
      catch (error) {
        const details = String(error.message || '');
        const invalidData = /^Data file "([^"]+)" is not valid JSON/.exec(details);
        if (invalidData) {
          issue(resolve(dirname(file), invalidData[1]), 'Invalid scenario JSON or configuration data.');
        } else {
          const known = /^(?:No run target is chosen|Config data is missing|Run target is missing|defaultTarget must be)/.test(details);
          issue(file, known ? details : 'The Playwright loader could not resolve scenario data or target settings.');
        }
      }
    }
    const walked = new Set();
    function scan(value, key, inspectScripts) {
      if (inspectScripts && key === 'runScript') {
        const ref = typeof value === 'string' ? value : value?.path;
        if (typeof ref !== 'string' || !ref.trim()) {
          issue(file, 'runScript must specify a YAML path.', lineOf(source, 'runScript:'));
        } else if (!ref.includes('${')) {
          const child = resolve(dirname(file), ref);
          if (!localFile(child)) issue(file, 'Missing reusable YAML: ' + ref, lineOf(source, ref));
          else inspect(fs.realpathSync(child), seen, stack, false);
        }
      }
      if (value && typeof value === 'object') {
        if (walked.has(value)) return;
        walked.add(value);
        for (const [name, entry] of Object.entries(value)) scan(entry, name, inspectScripts);
      } else if (typeof value === 'string' && /(?:^|[\\/])script-files[\\/]/i.test(value) &&
          !value.includes('${') && !value.includes('://') && /\.[\w]{1,12}$/u.test(value)) {
        const ref = value.replaceAll('\\', '/');
        const candidates = [resolve(dirname(file), ref), resolve(root, ref)];
        if (!candidates.some(path => localFile(path))) {
          issue(file, 'Missing scenario attachment: ' + ref, lineOf(source, value));
        }
      }
    }
    scan(document, '', true);
    if (loaded) {
      for (const ref of document.dataFiles ?? []) {
        try {
          const path = resolve(dirname(file), ref);
          // Encrypted config is checked by the actual loader. Plain references
          // in merged data are checked without returning any configuration values.
          scan(JSON.parse(fs.readFileSync(path, 'utf8')), '', false);
        } catch { /* Already checked by the actual loader. */ }
      }
    }
  } finally {
    stack.delete(file);
  }
}

for (const script of request.scripts) {
  process.env = { ...baseEnvironment };
  if (request.target) process.env.NOESIS_TARGET = request.target;
  scriptId = script.id;
  const file = resolve(root, script.filePath);
  if (!localFile(file)) issue(file, 'Scenario file is unavailable.');
  else inspect(fs.realpathSync(file), new Set(), new Set(), true);
}
process.stdout.write(JSON.stringify(issues));
