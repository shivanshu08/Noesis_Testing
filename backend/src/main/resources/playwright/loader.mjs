import { pathToFileURL } from 'node:url';

const runner = pathToFileURL(process.env.STUDIO_RUNNER_PATH).href;

// Attach before the framework enters its own CLI, keeping its argument parsing,
// target guards, reporting, runtime initialization and cleanup intact.
export async function load(url, context, nextLoad) {
  const result = await nextLoad(url, context);
  if (url !== runner) return result;
  const source = Buffer.from(result.source).toString('utf8');
  const marker = 'const currentModulePath =';
  if (!source.includes(marker)) throw new Error('Unsupported Noesis YAML runner entry point');
  const adapter = JSON.stringify(new URL('./checkpoints.mjs', import.meta.url).href);
  const instrumented = source
    .replaceAll('this.trackApplicationTabs(context);', 'await this.managerStartTrace(context);\n      this.trackApplicationTabs(context);')
    .replace('const context = this.page?.context();', 'await this.managerFinishTrace();\n      const context = this.page?.context();')
    .replace(marker, () => 'import { attachStudio } from ' + adapter + ';\nattachStudio(YamlTestRunner);\n' + marker);
  return { ...result, source: instrumented };
}
