import { unlinkSync, readFileSync, writeFileSync, renameSync } from 'node:fs';
import { join } from 'node:path';
import { createRequire } from 'node:module';
import { setTimeout as sleep } from 'node:timers/promises';
import { isDeepStrictEqual } from 'node:util';

export function attachStudio(Runner) {
  const directory = process.env.STUDIO_CONTROL_DIR;
  const pauseFile = join(directory, 'pause');
  const stateFile = join(directory, 'checkpoint.json');
  const sourceFile = process.env.STUDIO_SCENARIO_PATH;
  const yaml = createRequire(process.env.STUDIO_RUNNER_PATH)('js-yaml');
  let baseline = yaml.load(readFileSync(sourceFile, 'utf8'));
  const dispatch = Runner.prototype.runStep;
  if (typeof dispatch !== 'function') throw new Error('Noesis runner step boundary is unavailable');
  const record = Runner.prototype.recordResult;
  const traceContexts = new WeakMap();
  const recordedFailure = new WeakSet();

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

  Runner.prototype.runStep = async function (step, baseUrl, index, scope) {
    // Reusable scripts, nested loops and lifecycle steps have separate step arrays.
    if (!this.mainSteps || this.mainSteps[index] !== step || this.currentExecutionPhase !== 'steps') {
      return dispatch.call(this, step, baseUrl, index, scope);
    }
    const progress = (phase, extras = {}) => ({
      phase, step: index + 1, total: this.mainSteps.length,
      name: String(this.redact?.(step.name || 'Step ' + (index + 1)) ?? step.name ?? '').slice(0,240),
      canEdit: phase === 'paused', ...extras
    });
    const request = pauseRequest();
    if (request) {
      publish(progress('paused', {request}));
      while (pauseRequest() === request) await sleep(100);

      // Resume consumes the exact source approved by the Java server, independent
      // of external editor activity after the operator clicks Resume.
      const resumeFile = join(directory, 'resume-' + request + '.yaml');
      const corrected = yaml.load(readFileSync(resumeFile, 'utf8'));
      unlinkSync(resumeFile);
      const {steps: oldSteps, ...oldSetup} = baseline;
      const {steps: newSteps, ...newSetup} = corrected;
      if (!Array.isArray(newSteps) || !newSteps[index] ||
          !isDeepStrictEqual(oldSetup, newSetup) ||
          !isDeepStrictEqual(oldSteps.slice(0, index), newSteps.slice(0, index))) {
        throw new Error('Paused correction changed setup or already completed steps');
      }
      if (!isDeepStrictEqual(oldSteps, newSteps)) {
        const change = newSteps.length - this.mainSteps.length;
        // runSteps has already taken a reference to the pending object for reporting.
        // Preserve that identity and replace only the remaining sequence.
        for (const key of Object.keys(step)) delete step[key];
        Object.assign(step, newSteps[index]);
        this.mainSteps.splice(index + 1, this.mainSteps.length, ...newSteps.slice(index + 1));
        this.testCaseTotal += change;
      }
      baseline = corrected;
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
