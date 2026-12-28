import { unlinkSync, readFileSync, writeFileSync, renameSync } from 'node:fs';
import { join } from 'node:path';
import { createRequire } from 'node:module';
import { setTimeout as sleep } from 'node:timers/promises';
import { isDeepStrictEqual } from 'node:util';
import { replaceLoadedData } from './live-data.mjs';

export function attachStudio(Runner) {
  const directory = process.env.STUDIO_CONTROL_DIR;
  const pauseFile = join(directory, 'pause');
  const stateFile = join(directory, 'checkpoint.json');
  const resumeFile = join(directory, 'resume.json');
  const sourceFile = process.env.STUDIO_SCENARIO_PATH;
  const yaml = createRequire(process.env.STUDIO_RUNNER_PATH)('js-yaml');
  let baseline = yaml.load(readFileSync(sourceFile, 'utf8'));
  const dispatch = Runner.prototype.runStep;
  if (typeof dispatch !== 'function') throw new Error('Noesis runner step boundary is unavailable');
  const record = Runner.prototype.recordResult;
  const traceContexts = new WeakMap();
  const recordedFailure = new WeakSet();
  // Repeated in every later state, because Manager may read the file after the next step has started.
  let accepted = {};

  function saveFailure(runner, detail) {
    if (recordedFailure.has(runner)) return;
    const redact = text => String(runner.redact?.(String(text ?? '')) ?? text ?? '').slice(0, 3000);
    try {
      writeFileSync(join(directory, 'failure.json'), JSON.stringify({
        stepId: redact(detail.stepId),
        stepName: redact(detail.stepName),
        phase: redact(detail.phase),
        message: redact(detail.message),
        screenshot: detail.screenshot,
      }));
      recordedFailure.add(runner);
    } catch { console.warn('Manager could not save the failed step.'); }
  }

  if (typeof record === 'function') {
    Runner.prototype.recordResult = function (id, name, status, screenshots, seconds, error, ...rest) {
      const outcome = record.call(this, id, name, status, screenshots, seconds, error, ...rest);
      if (status === 'FAILED') {
        saveFailure(this, { stepId: id, stepName: name, phase: this.currentExecutionPhase, message: error, screenshot: screenshots?.at(-1) });
      }
      return outcome;
    };
  }

  Runner.prototype.managerStartTrace = async function (context) {
    try {
      await context.tracing.start({ screenshots: true, snapshots: true, sources: false });
      traceContexts.set(this, context);
    } catch { console.warn('Manager could not start the Playwright trace.'); }
  };

  Runner.prototype.managerFinishTrace = async function () {
    const context = traceContexts.get(this);
    if (!context) return;
    try {
      if (recordedFailure.has(this) || process.exitCode) {
        await context.tracing.stop({ path: join(directory, 'trace.zip') });
      } else {
        await context.tracing.stop();
      }
    } catch { console.warn('Manager could not save the Playwright trace.'); }
    finally { traceContexts.delete(this); }
  };

  function publish(state) {
    writeFileSync(stateFile + '.tmp', JSON.stringify(state));
    renameSync(stateFile + '.tmp', stateFile);
  }
  function pauseRequest() {
    try { return readFileSync(pauseFile, 'utf8'); }
    catch (e) { if (e.code === 'ENOENT') return ''; throw e; }
  }

  function correction() {
    let content;
    try { content = readFileSync(resumeFile, 'utf8'); }
    catch (e) { if (e.code === 'ENOENT') return null; throw e; }
    unlinkSync(resumeFile);
    return JSON.parse(content);
  }

  // The exact source approved by the Java server is used, independent of later editor activity.
  async function applyCorrection(runner, step, index, { yaml: source, data }) {
    const corrected = yaml.load(source);
    const {steps: oldSteps, ...oldSetup} = baseline;
    const {steps: newSteps, ...newSetup} = corrected;
    if (!Array.isArray(newSteps) || !newSteps[index] ||
        !isDeepStrictEqual(oldSetup, newSetup) ||
        !isDeepStrictEqual(oldSteps.slice(0, index), newSteps.slice(0, index))) {
      throw new Error('Paused correction changed setup or already completed steps');
    }
    const updated = data.length ? await replaceLoadedData(runner, sourceFile, source, data) : [];
    if (!isDeepStrictEqual(oldSteps, newSteps)) {
      const change = newSteps.length - runner.mainSteps.length;
      // runSteps has already taken a reference to the pending object for reporting.
      // Preserve that identity and replace only the remaining sequence.
      for (const key of Object.keys(step)) delete step[key];
      Object.assign(step, newSteps[index]);
      runner.mainSteps.splice(index + 1, runner.mainSteps.length, ...newSteps.slice(index + 1));
      runner.testCaseTotal += change;
    }
    baseline = corrected;
    return updated;
  }

  Runner.prototype.runStep = async function (step, baseUrl, index, scope) {
    // Reusable scripts, nested loops and lifecycle steps have separate step arrays.
    if (!this.mainSteps || this.mainSteps[index] !== step || this.currentExecutionPhase !== 'steps') {
      return dispatch.call(this, step, baseUrl, index, scope);
    }
    const progress = (phase, extras = {}) => ({
      phase, step: index + 1, total: this.mainSteps.length,
      name: String(this.redact?.(step.name || 'Step ' + (index + 1)) ?? step.name ?? '').slice(0,240),
      canEdit: phase === 'paused', ...accepted, ...extras
    });
    const request = pauseRequest();
    if (request) {
      publish(progress('paused', {request}));
      while (pauseRequest() === request) {
        const attempt = correction();
        if (!attempt) { await sleep(100); continue; }
        try {
          const updated = await applyCorrection(this, step, index, attempt);
          accepted = { resumed: attempt.attempt, updated };
          unlinkSync(pauseFile);
        } catch (error) {
          publish(progress('paused', { request, rejected: attempt.attempt, reason: error.reason, message: String(error.message) }));
        }
      }
    }
    publish(progress('executing'));
    try {
      const result = await dispatch.call(this, step, baseUrl, index, scope);
      publish(progress('completed'));
      return result;
    } catch (error) {
      saveFailure(this, { stepName: step.name, phase: 'steps', message: error?.message });
      publish(progress('failed'));
      throw error;
    }
  };
}
