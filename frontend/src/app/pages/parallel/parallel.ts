import { Component, ElementRef, OnDestroy, OnInit, computed, effect, inject, signal, viewChildren } from '@angular/core';
import { CommonModule } from '@angular/common';
import { ActivatedRoute, Router, RouterModule } from '@angular/router';
import { MessageService } from 'primeng/api';
import { ButtonModule } from 'primeng/button';
import { TagModule } from 'primeng/tag';
import { TooltipModule } from 'primeng/tooltip';
import { Observable } from 'rxjs';
import { LiveEditor } from '../../components/live-editor/live-editor';
import { ExecutionLane, ExecutionLog, ExecutionRun } from '../../models/interfaces';
import { ExecutionService } from '../../services/execution.service';

const REFRESH_MS = 2000;
const LOG_LINES = 60;
const LIVE = ['running', 'paused'];

/** Shows every browser of a live run side by side, with controls for each script. */
@Component({
  selector: 'app-parallel',
  imports: [CommonModule, RouterModule, ButtonModule, TagModule, TooltipModule, LiveEditor],
  templateUrl: './parallel.html',
  styleUrl: './parallel.scss',
})
export class Parallel implements OnInit, OnDestroy {
  private readonly execution = inject(ExecutionService);
  private readonly messages = inject(MessageService);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);

  readonly loading = signal(true);
  readonly offline = signal(false);
  readonly runs = signal<ExecutionRun[]>([]);
  readonly run = signal<ExecutionRun | null>(null);
  readonly logs = signal<Record<number, ExecutionLog[]>>({});
  readonly now = signal(Date.now());
  /** The controls that wait for the server, as "scriptId:action". */
  readonly busy = signal<string[]>([]);
  /** Stopping cannot be undone, so the stop button asks once more. */
  readonly confirmStop = signal<number | null>(null);
  readonly editing = signal<number | null>(null);

  readonly lanes = computed(() => [...(this.run()?.runMetadata?.lanes || [])].sort((a, b) => a.browser - b.browser));
  readonly editedLane = computed(() => this.lanes().find(lane => lane.scriptId === this.editing()) ?? null);
  readonly otherLanes = computed(() => this.lanes().filter(lane => lane.scriptId !== this.editing()));
  readonly live = computed(() => LIVE.includes(this.run()?.status || ''));
  readonly waiting = computed(() => (this.run()?.results || []).filter(result => ['pending', 'queued'].includes(result.status)));
  readonly finished = computed(() => (this.run()?.results || []).filter(result => ['passed', 'failed', 'error', 'skipped'].includes(result.status)));
  readonly canPauseAll = computed(() => this.live() && !this.run()?.runMetadata?.holding && !!this.run()?.runMetadata?.pauseSupported
    && (this.waiting().length > 0 || this.lanes().some(lane => lane.status === 'running')));
  readonly canContinueAll = computed(() => this.live() && (!!this.run()?.runMetadata?.holding || this.lanes().some(lane => lane.status === 'paused' || lane.status === 'pausing')));

  private readonly logBoxes = viewChildren<ElementRef<HTMLElement>>('log');
  private timer: ReturnType<typeof setInterval> | null = null;
  private stopTimer: ReturnType<typeof setTimeout> | null = null;
  private runId = 0;
  private lastLogId = 0;
  private loadingRun = false;
  private loadingLogs = false;

  constructor() {
    effect(() => {
      this.logs();
      const boxes = this.logBoxes().map(box => box.nativeElement);
      // Follow the newest line, unless the person scrolled up to read.
      const following = boxes.filter(box => box.scrollHeight - box.scrollTop - box.clientHeight < 60);
      requestAnimationFrame(() => following.forEach(box => { box.scrollTop = box.scrollHeight; }));
    });
  }

  ngOnInit(): void {
    this.runId = Number(this.route.snapshot.queryParamMap.get('run')) || 0;
    this.refresh();
    this.timer = setInterval(() => this.refresh(), REFRESH_MS);
  }

  ngOnDestroy(): void {
    if (this.timer) clearInterval(this.timer);
    if (this.stopTimer) clearTimeout(this.stopTimer);
  }

  open(runId: number): void {
    this.runId = runId;
    this.lastLogId = 0;
    this.logs.set({});
    this.run.set(null);
    this.editing.set(null);
    this.loading.set(true);
    this.loadingRun = this.loadingLogs = false;
    this.router.navigate([], { relativeTo: this.route, queryParams: { run: runId }, replaceUrl: true });
    this.loadRun();
  }

  pause(scriptId = 0): void {
    this.control(scriptId, 'pause', this.execution.pauseRun(this.runId, scriptId || undefined),
      scriptId ? 'It stops before its next step.' : 'Every script stops before its next step and no further script starts.');
  }

  resume(scriptId = 0): void {
    this.control(scriptId, 'resume', this.execution.resumeRun(this.runId, scriptId || undefined), 'Continuing from the same step.');
  }

  stop(scriptId = 0): void {
    if (this.stopTimer) clearTimeout(this.stopTimer);
    if (this.confirmStop() !== scriptId) {
      this.confirmStop.set(scriptId);
      this.stopTimer = setTimeout(() => this.confirmStop.set(null), 5000);
      return;
    }
    this.confirmStop.set(null);
    this.control(scriptId, 'stop', this.execution.stopRun(this.runId, scriptId || undefined), scriptId ? 'The other scripts keep running.' : 'The whole run is stopping.');
  }

  editorContinued(): void {
    this.editing.set(null);
    this.messages.add({ severity: 'success', summary: 'Continuing', detail: 'The script goes on from the same step.' });
    this.loadRun();
  }

  isBusy(scriptId: number, action: string): boolean { return this.busy().includes(`${scriptId}:${action}`); }

  percent(lane: ExecutionLane): number {
    const total = lane.checkpoint?.total || 0;
    return total ? Math.round(100 * Math.max(0, (lane.checkpoint?.step || 1) - 1) / total) : 0;
  }

  elapsed(from?: string): string {
    if (!from) return '';
    return this.duration(Math.max(0, this.now() - new Date(from).getTime()));
  }

  duration(milliseconds?: number): string {
    if (milliseconds == null) return '';
    const seconds = Math.round(Number(milliseconds) / 1000);
    return seconds < 60 ? `${seconds}s` : `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
  }

  laneLabel(lane: ExecutionLane): string {
    return { running: 'Running', pausing: 'Pausing after this step', paused: 'Paused', stopping: 'Stopping' }[lane.status];
  }

  severity(status: string): 'success' | 'info' | 'warn' | 'danger' | 'secondary' {
    switch (status) {
      case 'passed': return 'success';
      case 'failed':
      case 'error':
      case 'stopping': return 'danger';
      case 'paused':
      case 'pausing': return 'warn';
      case 'running': return 'info';
      default: return 'secondary';
    }
  }

  private refresh(): void {
    this.now.set(Date.now());
    this.execution.getRuns({ limit: 50 }, true).subscribe({
      next: runs => {
        this.offline.set(false);
        this.runs.set(runs.filter(run => [...LIVE, 'queued'].includes(run.status)));
        // Without a chosen run, show the one that is live now.
        if (!this.runId) this.runId = (this.runs().find(run => LIVE.includes(run.status)) ?? this.runs()[0])?.id || 0;
        if (this.runId) this.loadRun();
        else this.loading.set(false);
      },
      error: () => { this.offline.set(true); this.loading.set(false); },
    });
  }

  private loadRun(): void {
    const runId = this.runId;
    const finished = this.run()?.id === runId && !this.live() && this.run()?.status !== 'queued';
    if (finished) return;
    if (!this.loadingRun) {
      this.loadingRun = true;
      this.execution.getRunDetails(runId, true).subscribe({
        next: run => {
          if (runId !== this.runId) return;
          this.loadingRun = false;
          this.run.set(run);
          this.loading.set(false);
          if (this.editing() && !this.editedLane()) {
            this.editing.set(null);
            this.messages.add({ severity: 'warn', summary: 'Script ended', detail: 'The script is no longer running, so the editor was closed.' });
          }
        },
        error: error => {
          if (runId !== this.runId) return;
          this.loadingRun = false;
          this.loading.set(false);
          if (error?.status === 404 || error?.status === 403) {
            this.runId = 0;
            this.messages.add({ severity: 'warn', summary: 'Run not available', detail: error?.error?.error || 'This run could not be opened.' });
          }
        },
      });
    }
    if (!this.loadingLogs) {
      this.loadingLogs = true;
      this.execution.getLogs(runId, true, this.lastLogId).subscribe({
        next: lines => {
          if (runId !== this.runId) return;
          this.loadingLogs = false;
          if (!lines.length) return;
          this.lastLogId = Math.max(this.lastLogId, ...lines.map(line => line.id || 0));
          this.logs.update(logs => {
            const next = { ...logs };
            for (const line of lines) if (line.scriptId) next[line.scriptId] = [...(next[line.scriptId] || []), line];
            for (const key of Object.keys(next)) next[Number(key)] = next[Number(key)].slice(-LOG_LINES);
            return next;
          });
        },
        error: () => { if (runId === this.runId) this.loadingLogs = false; },
      });
    }
  }

  private control(scriptId: number, action: string, request: Observable<unknown>, detail: string): void {
    const key = `${scriptId}:${action}`;
    if (this.busy().includes(key)) return;
    this.busy.update(keys => [...keys, key]);
    const done = () => this.busy.update(keys => keys.filter(other => other !== key));
    request.subscribe({
      next: () => {
        done();
        this.messages.add({ severity: 'info', summary: { pause: 'Pausing', resume: 'Continuing', stop: 'Stopping' }[action], detail });
        this.loadRun();
      },
      error: error => {
        done();
        if (action === 'resume' && scriptId && error?.error?.reason === 'data') this.editing.set(scriptId);
        this.messages.add({ severity: 'error', summary: `Could not ${action}`, detail: error?.error?.error || 'The server did not answer. Try again.' });
        this.loadRun();
      },
    });
  }
}
