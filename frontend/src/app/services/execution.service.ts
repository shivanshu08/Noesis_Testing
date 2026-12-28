import { Injectable, signal } from '@angular/core';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable, Subject, catchError, retry, tap, throwError } from 'rxjs';
import { environment } from '../../environments/environment';
import { ExecutionOptions, ExecutionRun, ResultMail, ExecutionLog, DashboardStats, ScheduledRun, ExecutionArtifact, RetryExecutionPlan } from '../models/interfaces';
import { SessionService } from './session.service';
import { backgroundRequest } from './loading.service';

@Injectable({ providedIn: 'root' })
export class ExecutionService {
  private readonly apiUrl = `${environment.apiUrl}/execution`;
  private runPollHandle: number | null = null;
  private globalPollHandle: number | null = null;
  private lastRunLogId = 0;
  private seenRunLogKeys = new Set<string>();
  private seenGlobalTerminalRunIds = new Set<number>();
  private globalPollInitialized = false;
  private currentRunSessionHoldKey: string | null = null;
  private readonly globalExecutionHoldKey = 'execution-global-active';

  readonly liveLogs = signal<ExecutionLog[]>([]);
  readonly liveRun = signal<ExecutionRun | null>(null);
  readonly activeRunStatus = signal<string | null>(null);
  readonly artifactsReady = signal<ExecutionArtifact[]>([]);
  
  readonly globalRunUpdates = new Subject<any>();

  constructor(private http: HttpClient, private sessionService: SessionService) {}

  initGlobalSocket(): void {
    if (this.globalPollHandle === null) {
      const poll = () => {
        this.getRuns({ limit: 20 }, true).subscribe({
          next: (runs) => {
            const hasActiveRun = runs.some(run => this.isSessionProtectedRunStatus(run.status));
            if (hasActiveRun) {
              this.sessionService.holdExecutionTimeout(this.globalExecutionHoldKey);
            } else {
              this.sessionService.releaseExecutionTimeout(this.globalExecutionHoldKey);
            }

            const terminalRuns = runs.filter(run => this.isTerminalRunStatus(run.status));
            if (!this.globalPollInitialized) {
              terminalRuns.forEach(run => this.seenGlobalTerminalRunIds.add(run.id));
              this.globalPollInitialized = true;
              return;
            }
            terminalRuns.forEach(run => {
              if (this.seenGlobalTerminalRunIds.has(run.id)) return;
              this.seenGlobalTerminalRunIds.add(run.id);
              this.globalRunUpdates.next({
                runId: run.id,
                runName: run.runName,
                status: run.status,
              });
            });
          },
          error: () => {},
        });
      };
      poll();
      this.globalPollHandle = window.setInterval(poll, 5000);
    }
  }

  private isTerminalRunStatus(status: string | null | undefined): boolean {
    return ['passed', 'failed', 'error', 'stopped'].includes(String(status || '').toLowerCase());
  }

  private isSessionProtectedRunStatus(status: string | null | undefined): boolean {
    return ['queued', 'running', 'paused'].includes(String(status || '').toLowerCase());
  }

  runScripts(scriptIds: number[], suiteName?: string, environmentName = 'local', options?: { mode: 'preExecution' | 'postExecution'; headless: boolean; target: string; continueOnFailure: boolean; suiteId?: number; parallel?: number; resultMail?: ResultMail }): Observable<{
    runId: number;
    queuePosition?: number;
    message: string;
    totalScripts: number;
    resolvedScriptIds?: number[];
    autoIncludedDependencyIds?: number[];
  }> {
    const startHoldKey = `execution-start-${Date.now()}`;
    this.sessionService.holdExecutionTimeout(startHoldKey);

    return this.http.post<{
      runId: number;
      queuePosition?: number;
      message: string;
      totalScripts: number;
      resolvedScriptIds?: number[];
      autoIncludedDependencyIds?: number[];
    }>(`${this.apiUrl}/run`, {
      scriptIds,
      suiteName,
      environment: environmentName,
      ...options,
    }).pipe(
      tap(response => {
        this.sessionService.releaseExecutionTimeout(startHoldKey);
        this.holdRunSession(response.runId);
      }),
      catchError(error => {
        this.sessionService.releaseExecutionTimeout(startHoldKey);
        return throwError(() => error);
      })
    );
  }

  /** Limits and people for the run and schedule dialogs. */
  getOptions(): Observable<ExecutionOptions> {
    return this.http.get<ExecutionOptions>(`${this.apiUrl}/options`, { context: backgroundRequest(true) });
  }

  // The three controls act on the whole run, or on one script of it when scriptId is given.

  stopRun(runId: number, scriptId?: number): Observable<any> {
    return this.http.post(`${this.apiUrl}/stop/${runId}`, { scriptId });
  }

  pauseRun(runId: number, scriptId?: number): Observable<any> {
    return this.http.post(`${this.apiUrl}/pause/${runId}`, { scriptId });
  }

  resumeRun(runId: number, scriptId?: number, keepLoadedData = false): Observable<any> {
    return this.http.post(`${this.apiUrl}/resume/${runId}`, { scriptId, keepLoadedData });
  }

  rebuildRun(runId: number): Observable<any> {
    return this.http.post(`${this.apiUrl}/rebuild/${runId}`, {});
  }

  getRuns(filters?: { status?: string; limit?: number; offset?: number }, background = false): Observable<ExecutionRun[]> {
    let params = new HttpParams();
    if (filters?.status) params = params.set('status', filters.status);
    if (filters?.limit) params = params.set('limit', filters.limit.toString());
    if (filters?.offset) params = params.set('offset', filters.offset.toString());
    return this.http.get<ExecutionRun[]>(`${this.apiUrl}/runs`, { params, context: backgroundRequest(background) }).pipe(retry(2));
  }

  getRunDetails(runId: number, background = false): Observable<ExecutionRun> {
    return this.http.get<ExecutionRun>(`${this.apiUrl}/runs/${runId}`, { context: backgroundRequest(background) }).pipe(retry(1));
  }

  getRetryPlan(runId: number): Observable<RetryExecutionPlan> {
    return this.http.get<RetryExecutionPlan>(`${this.apiUrl}/runs/${runId}/retry`);
  }

  retryFailed(runId: number, revision: string): Observable<{runId: number}> {
    return this.http.post<{runId: number}>(`${this.apiUrl}/runs/${runId}/retry`, {revision}).pipe(
      tap(response => this.holdRunSession(response.runId)),
    );
  }

  checkEnvironment(target: string): Observable<{status: string; target?: string; url?: string; httpStatus?: number; latencyMs?: number; message: string}> {
    return this.http.post<any>(this.apiUrl + '/environment-check', {target});
  }

  getTraceViewer(artifactId: number): Observable<{path: string}> {
    return this.http.post<{path: string}>(`${this.apiUrl}/artifacts/${artifactId}/trace-view`, {});
  }

  getArtifactBlob(artifactId: number): Observable<Blob> {
    return this.http.get(this.getArtifactDownloadUrl(artifactId), {responseType: 'blob'});
  }

  getStats(background = false): Observable<DashboardStats> {
    return this.http.get<DashboardStats>(`${this.apiUrl}/stats`, { context: backgroundRequest(background) }).pipe(retry(2));
  }

  getLogs(runId: number, background = false, after = 0): Observable<ExecutionLog[]> {
    const params = after > 0 ? new HttpParams().set('after', String(after)) : undefined;
    return this.http.get<ExecutionLog[]>(`${this.apiUrl}/logs/${runId}`, { params, context: backgroundRequest(background) });
  }

  getArtifacts(runId: number, background = false): Observable<ExecutionArtifact[]> {
    return this.http.get<ExecutionArtifact[]>(`${this.apiUrl}/runs/${runId}/artifacts`, { context: backgroundRequest(background) });
  }

  getArtifactDownloadUrl(artifactId: number): string {
    return `${this.apiUrl}/artifacts/${artifactId}/download`;
  }

  mailArtifacts(runId: number, data: {
    recipients: string[];
    artifactIds: number[];
    subject?: string;
    message?: string;
  }): Observable<{ message: string; artifactCount: number; recipientCount: number }> {
    return this.http.post<{ message: string; artifactCount: number; recipientCount: number }>(
      `${this.apiUrl}/runs/${runId}/artifacts/mail`,
      data
    );
  }

  downloadArtifactBlob(artifactId: number, fileName: string): void {
    this.http.get(`${this.apiUrl}/artifacts/${artifactId}/download`, { responseType: 'blob' }).subscribe({
      next: (blob) => {
        const url = window.URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = fileName;
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        window.URL.revokeObjectURL(url);
      },
      error: (err) => console.error('Artifact download failed', err),
    });
  }

  // ---- Schedule Methods ----

  createSchedule(data: {
    name: string;
    scriptIds?: number[];
    suiteId?: number;
    cronExpression: string;
    environment?: string;
    description?: string;
    isOneTime?: boolean;
    mode?: string;
    target?: string;
    headless?: boolean;
    continueOnFailure?: boolean;
    parallel?: number;
    resultMail?: ResultMail;
  }): Observable<ScheduledRun> {
    return this.http.post<ScheduledRun>(`${this.apiUrl}/schedule`, data);
  }

  getSchedules(): Observable<ScheduledRun[]> {
    return this.http.get<ScheduledRun[]>(`${this.apiUrl}/schedules`).pipe(retry(1));
  }

  updateSchedule(id: number, data: Partial<{ name: string; cronExpression: string; isActive: boolean; environment: string; description: string }>): Observable<any> {
    return this.http.put(`${this.apiUrl}/schedules/${id}`, data);
  }

  deleteSchedule(id: number): Observable<any> {
    return this.http.delete(`${this.apiUrl}/schedules/${id}`);
  }

  // Live run updates are polled from the Java API.
  connectToRun(runId: number): void {
    this.liveLogs.set([]);
    this.artifactsReady.set([]);
    this.liveRun.set(null);
    this.activeRunStatus.set('running');
    this.lastRunLogId = 0;
    this.seenRunLogKeys.clear();

    this.disconnectFromRun();
    this.holdRunSession(runId);

    const poll = () => {
      this.getLogs(runId, true).subscribe({
        next: logs => {
          const fresh = logs.filter(log => {
            if (typeof log.id === 'number') {
              if (log.id <= this.lastRunLogId) return false;
              this.lastRunLogId = Math.max(this.lastRunLogId, log.id);
              return true;
            }
            const key = `${log.timestamp}|${log.level}|${log.message}`;
            if (this.seenRunLogKeys.has(key)) return false;
            this.seenRunLogKeys.add(key);
            return true;
          });
          if (fresh.length > 0) this.liveLogs.set(fresh);
        },
        error: () => {},
      });

      this.getRunDetails(runId, true).subscribe({
        next: run => {
          this.liveRun.set(run);
          this.activeRunStatus.set(run.status);
          if (this.isSessionProtectedRunStatus(run.status)) {
            this.holdRunSession(runId);
          } else {
            this.releaseRunSession();
          }
          if (run.status !== 'queued' && run.status !== 'running' && run.status !== 'paused') {
            this.getArtifacts(runId, true).subscribe({
              next: artifacts => this.artifactsReady.set(artifacts),
              error: () => {},
            });
            this.disconnectFromRun();
          }
        },
        error: () => {},
      });
    };

    poll();
    this.runPollHandle = window.setInterval(poll, 2000);
  }

  disconnectFromRun(): void {
    if (this.runPollHandle !== null) {
      window.clearInterval(this.runPollHandle);
      this.runPollHandle = null;
    }
    this.releaseRunSession();
    this.lastRunLogId = 0;
    this.seenRunLogKeys.clear();
  }

  private holdRunSession(runId: number): void {
    const key = `execution-run-${runId}`;
    if (this.currentRunSessionHoldKey && this.currentRunSessionHoldKey !== key) {
      this.sessionService.releaseExecutionTimeout(this.currentRunSessionHoldKey);
    }
    this.currentRunSessionHoldKey = key;
    this.sessionService.holdExecutionTimeout(key);
  }

  private releaseRunSession(): void {
    if (!this.currentRunSessionHoldKey) return;
    this.sessionService.releaseExecutionTimeout(this.currentRunSessionHoldKey);
    this.currentRunSessionHoldKey = null;
  }
}
