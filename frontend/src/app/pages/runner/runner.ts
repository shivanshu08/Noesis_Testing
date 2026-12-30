import { Component, OnInit, OnDestroy, signal, ViewChild, ElementRef, HostListener, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { ActivatedRoute, Router } from '@angular/router';
import { FormsModule } from '@angular/forms';
import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { CheckboxModule } from 'primeng/checkbox';
import { SelectModule } from 'primeng/select';
import { InputTextModule } from 'primeng/inputtext';
import { TagModule } from 'primeng/tag';
import { DividerModule } from 'primeng/divider';
import { PanelModule } from 'primeng/panel';
import { BadgeModule } from 'primeng/badge';
import { TooltipModule } from 'primeng/tooltip';
import { ProgressBarModule } from 'primeng/progressbar';
import { DialogModule } from 'primeng/dialog';
import { TextareaModule } from 'primeng/textarea';
import { ToggleButtonModule } from 'primeng/togglebutton';
import { ToggleSwitchModule } from 'primeng/toggleswitch';
import { DatePickerModule } from 'primeng/datepicker';
import { ScriptService } from '../../services/script.service';
import { ExecutionService } from '../../services/execution.service';
import { Script, ScriptCategory, ScheduledRun, ExecutionArtifact, ExecutionRun } from '../../models/interfaces';
import { AuthService } from '../../services/auth.service';
import { MessageService } from 'primeng/api';
import { Subscription } from 'rxjs';
import { ScenarioValidationIssue } from '../../models/interfaces';
import { ValidationIssues } from '../../components/validation-issues/validation-issues';
import { RunOptions, RunOptionsValue } from '../../components/run-options/run-options';

interface SelectableScript extends Script {
  selected: boolean;
  dependencies: number[];
  dependencyCount: number;
  dependentCount: number;
}

interface CronPreset {
  label: string;
  icon: string;
  cron: string;
  description: string;
}

@Component({
  selector: 'app-runner',
  standalone: true,
  imports: [
    CommonModule, FormsModule, CardModule, ButtonModule, CheckboxModule,
    SelectModule, InputTextModule, TagModule, DividerModule, PanelModule,
    BadgeModule, TooltipModule, ProgressBarModule, DialogModule,
    TextareaModule, ToggleButtonModule, ToggleSwitchModule, DatePickerModule,
    ValidationIssues, RunOptions
  ],
  templateUrl: './runner.html',
  styleUrl: './runner.scss',
})
export class Runner implements OnInit, OnDestroy {
  private router = inject(Router);
  private route = inject(ActivatedRoute);
  @ViewChild('logContainer') logContainer!: ElementRef;

  scripts = signal<SelectableScript[]>([]);
  categories = signal<ScriptCategory[]>([]);
  logs = signal<string[]>([]);
  loading = signal(true);
  running = signal(false);
  currentRunId = signal<number | null>(null);
  runStatus = signal<string>('');
  schedules = signal<ScheduledRun[]>([]);
  artifacts = signal<ExecutionArtifact[]>([]);
  latestRunDetails = signal<ExecutionRun | null>(null);
  runValidationIssues = signal<ScenarioValidationIssue[]>([]);

  selectedCategory: number | null = null;
  searchTerm = '';
  showOnlySelected = false;
  showOnlyDependencies = false;
  autoScroll = true;
  private scriptRegistrySubscription?: Subscription;
  private querySelectionApplied = false;
  private requestedScriptIds: number[] = [];
  private requestedSuiteId?: number;

  // Execution Progress
  executionProgress = signal(0);
  completedScripts = signal(0);
  totalExecutionScripts = signal(0);
  currentExecutingScript = signal('');

  /** Browsers and result email of the open run or schedule dialog. */
  readonly runOptions = signal<RunOptionsValue>({ parallel: 1, resultMail: { when: 'never', recipients: [], attachReports: true } });

  // Run Confirmation Dialog
  showRunConfirm = false;
  runName = '';
  plannedScriptOrderIds: number[] = [];
  autoIncludedDependencyIds: number[] = [];
  dependencyCyclePathIds: number[] = [];

  // Dependency Configuration Dialog
  showDependencyDialog = false;
  showDependencyMapDialog = false;
  dependencyTargetScriptId: number | null = null;
  dependencyMapScriptId: number | null = null;
  dependencyDraftIds: number[] = [];
  savingDependencies = false;

  // Schedule Dialog
  showScheduleDialog = false;
  scheduleName = '';
  scheduleCron = '';
  scheduleType: 'recurring' | 'once' = 'recurring';
  scheduleDate: Date | null = null;
  minScheduleDate: Date = new Date();
  scheduleDescription = '';
  scheduleEnvironment = 'local';
  executionEnvironment = 'local';
  executionMode: 'postExecution' | 'preExecution' = 'postExecution';
  readonly modeOptions = [{ label: 'Post-execution', value: 'postExecution' }, { label: 'Pre-execution', value: 'preExecution' }];
  targetOptions = signal([{ label: 'Runner default', value: '' }]);
  headless = true;
  target = '';
  environmentCheck = signal<{status: string; target?: string; url?: string; httpStatus?: number; latencyMs?: number; message: string} | null>(null);
  checkingEnvironment = signal(false);
  targetAcknowledged = false;
  continueOnFailure = false;
  savingSchedule = false;

  // Timer
  elapsedSeconds = 0;
  private timerInterval: any = null;
  private executionCheckInterval: ReturnType<typeof setInterval> | null = null;

  // Scheduled Runs Panel
  showSchedulesPanel = false;
  loadingSchedules = false;

  // Artifact mail dialog
  showMailArtifactsDialog = false;
  mailRecipients = '';
  mailSubject = '';
  mailMessage = '';
  mailArtifactIds: number[] = [];
  mailingArtifacts = false;

  // Cron presets — daily & weekly
  cronPresets: CronPreset[] = [
    { label: 'Daily 6 AM', icon: 'pi pi-sun', cron: '0 6 * * *', description: 'Every day at 6:00 AM' },
    { label: 'Daily 9 AM', icon: 'pi pi-clock', cron: '0 9 * * *', description: 'Every day at 9:00 AM' },
    { label: 'Daily 12 PM', icon: 'pi pi-clock', cron: '0 12 * * *', description: 'Every day at 12:00 PM' },
    { label: 'Daily 6 PM', icon: 'pi pi-moon', cron: '0 18 * * *', description: 'Every day at 6:00 PM' },
    { label: 'Daily 9 PM', icon: 'pi pi-moon', cron: '0 21 * * *', description: 'Every day at 9:00 PM' },
    { label: 'Weekdays 9 AM', icon: 'pi pi-briefcase', cron: '0 9 * * 1-5', description: 'Monday to Friday at 9:00 AM' },
    { label: 'Monday 9 AM', icon: 'pi pi-calendar', cron: '0 9 * * 1', description: 'Every Monday at 9:00 AM' },
    { label: 'Friday 6 PM', icon: 'pi pi-calendar', cron: '0 18 * * 5', description: 'Every Friday at 6:00 PM' },
    { label: 'Monthly on the 1st', icon: 'pi pi-calendar', cron: '0 6 1 * *', description: 'Day 1 of every month at 6:00 AM' },
    { label: 'Sunday Midnight', icon: 'pi pi-calendar', cron: '0 0 * * 0', description: 'Every Sunday at midnight' },
  ];

  selectedPreset: CronPreset | null = null;

  environments = [
    { label: 'Local', value: 'local' },
    { label: 'Staging', value: 'staging' },
    { label: 'Validation', value: 'validation' },
  ];

  constructor(
    private scriptService: ScriptService,
    private executionService: ExecutionService,
    private messageService: MessageService,
    public auth: AuthService
  ) {}

  ngOnInit() {
    this.loadRegistryData();
    this.scriptService.getTargets().subscribe({
      next: targets => this.targetOptions.set([{ label: 'Runner default', value: '' }, ...targets.map(t => ({ label: t, value: t }))]),
      error: () => this.messageService.add({severity: 'warn', summary: 'Target list unavailable', detail: 'Only the runner default is currently available.'})
    });
    this.scriptRegistrySubscription = this.scriptService.scriptRegistryUpdated$.subscribe(() => {
      this.loadRegistryData();
    });
    this.loadSchedules();
  }

  ngOnDestroy() {
    if (this.currentRunId()) {
      this.executionService.disconnectFromRun();
    }
    this.clearExecutionCheckInterval();
    this.scriptRegistrySubscription?.unsubscribe();
    this.stopTimer();
  }

  // ---- Keyboard Shortcuts ----
  @HostListener('document:keydown', ['$event'])
  handleKeyboardShortcut(event: KeyboardEvent) {
    // Ctrl+Enter = Run Selected
    if (event.ctrlKey && event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      if (this.selectedCount > 0 && !this.running()) {
        this.openRunConfirm();
      }
    }
    // Ctrl+Shift+S = Schedule
    if (event.ctrlKey && event.shiftKey && event.key === 'S') {
      event.preventDefault();
      if (this.selectedCount > 0 && !this.running()) {
        this.openScheduleDialog();
      }
    }
  }

  // ---- Script Selection ----

  get filteredScripts(): SelectableScript[] {
    let results = this.scripts();
    if (this.searchTerm) {
      const term = this.searchTerm.toLowerCase();
      results = results.filter(s => s.name.toLowerCase().includes(term) || s.className.toLowerCase().includes(term));
    }
    if (this.selectedCategory) {
      results = results.filter(s => s.categoryId === this.selectedCategory);
    }
    if (this.showOnlySelected) {
      results = results.filter(s => s.selected);
    }
    if (this.showOnlyDependencies) {
      results = results.filter(s => (s.dependencyCount || 0) > 0 || (s.dependentCount || 0) > 0);
    }
    return results;
  }

  get selectedScripts(): SelectableScript[] {
    const selected = this.scripts().filter(script => script.selected);
    if (!this.requestedScriptIds.length) return selected;
    const order = new Map(this.requestedScriptIds.map((id, index) => [id, index]));
    return selected.sort((a, b) => (order.get(a.id) ?? order.size) - (order.get(b.id) ?? order.size));
  }

  private suiteIdForSelection(ids: number[]): number | undefined {
    return ids.length === this.requestedScriptIds.length && ids.every((id, i) => id === this.requestedScriptIds[i])
      ? this.requestedSuiteId
      : undefined;
  }

  get selectedCount(): number {
    return this.selectedScripts.length;
  }

  get dependencyEnabledCount(): number {
    return this.filteredScripts.filter((script) => (script.dependencyCount || 0) > 0 || (script.dependentCount || 0) > 0).length;
  }

  get activeScheduleCount(): number {
    return this.schedules().filter((schedule) => schedule.isActive).length;
  }

  get hasRunnerMetricFilter(): boolean {
    return !!this.searchTerm || !!this.selectedCategory || this.showOnlySelected || this.showOnlyDependencies;
  }

  get dependencyTargetScript(): SelectableScript | null {
    const scriptId = this.dependencyTargetScriptId;
    if (!scriptId) return null;
    return this.scripts().find((script) => script.id === scriptId) || null;
  }

  get dependencyCandidates(): SelectableScript[] {
    const targetId = this.dependencyTargetScriptId;
    if (!targetId) return [];

    return this.scripts()
      .filter((script) => script.id !== targetId && script.isActive)
      .sort((a, b) => a.name.localeCompare(b.name));
  }

  get dependencyMapScript(): SelectableScript | null {
    const scriptId = this.dependencyMapScriptId;
    if (!scriptId) return null;
    return this.scripts().find((script) => script.id === scriptId) || null;
  }

  get dependencyMapPrerequisites(): SelectableScript[] {
    const script = this.dependencyMapScript;
    if (!script) return [];
    const dependencyIds = new Set(script.dependencies || []);
    return this.scripts()
      .filter((candidate) => dependencyIds.has(candidate.id))
      .sort((a, b) => a.name.localeCompare(b.name));
  }

  get dependencyMapDependents(): SelectableScript[] {
    const scriptId = this.dependencyMapScriptId;
    if (!scriptId) return [];
    return this.scripts()
      .filter((candidate) => (candidate.dependencies || []).includes(scriptId))
      .sort((a, b) => a.name.localeCompare(b.name));
  }

  get hasDependencyCycleInSelection(): boolean {
    return this.dependencyCyclePathIds.length > 0;
  }

  get plannedScriptTotalCount(): number {
    return this.plannedScriptOrderIds.length > 0 ? this.plannedScriptOrderIds.length : this.selectedCount;
  }

  get autoIncludedDependencyCount(): number {
    return this.autoIncludedDependencyIds.length;
  }

  get dependencyCyclePathLabel(): string {
    if (this.dependencyCyclePathIds.length === 0) {
      return '';
    }

    return this.dependencyCyclePathIds.map((id) => this.getScriptNameById(id)).join(' -> ');
  }

  get confirmPreviewRows(): Array<{ scriptId: number; scriptName: string; isAutoDependency: boolean }> {
    const orderedIds = this.plannedScriptOrderIds.length > 0
      ? this.plannedScriptOrderIds
      : this.selectedScripts.map((script) => script.id);
    const autoDependencySet = new Set(this.autoIncludedDependencyIds);

    return orderedIds.map((scriptId) => ({
      scriptId,
      scriptName: this.getScriptNameById(scriptId),
      isAutoDependency: autoDependencySet.has(scriptId),
    }));
  }

  selectAll() {
    const filtered = this.filteredScripts;
    const allSelected = filtered.every(s => s.selected);
    const updated = this.scripts().map(s => {
      if (filtered.find(f => f.id === s.id)) {
        return { ...s, selected: !allSelected };
      }
      return s;
    });
    this.scripts.set(updated);
  }

  clearSelection() {
    this.scripts.update(list => list.map(s => ({ ...s, selected: false })));
    if (this.showOnlySelected) {
      this.showOnlySelected = false;
    }
  }

  toggleScript(id: number) {
    this.scripts.update(list => list.map(s =>
      s.id === id ? { ...s, selected: !s.selected } : s
    ));
  }

  selectCategory(catId: number) {
    this.scripts.update(list => list.map(s =>
      s.categoryId === catId ? { ...s, selected: true } : s
    ));
  }

  showAllScriptsMetric() {
    this.searchTerm = '';
    this.selectedCategory = null;
    this.showOnlySelected = false;
    this.showOnlyDependencies = false;
  }

  showSelectedScriptsMetric() {
    this.showOnlySelected = !this.showOnlySelected;
    if (this.showOnlySelected) {
      this.showOnlyDependencies = false;
    }
  }

  showCategoriesMetric() {
    this.selectedCategory = null;
    this.showOnlySelected = false;
    this.showOnlyDependencies = false;
  }

  showDependencyScriptsMetric() {
    this.showOnlyDependencies = !this.showOnlyDependencies;
    if (this.showOnlyDependencies) {
      this.showOnlySelected = false;
    }
  }

  openSchedulesMetric() {
    this.showSchedulesPanel = true;
    this.loadSchedules();
  }

  runIndividualScript(event: Event, scriptId: number) {
    event.stopPropagation();
    if (!this.running()) {
      this.scripts.update(list => list.map(s => ({ ...s, selected: s.id === scriptId })));
      this.openRunConfirm();
    }
  }

  openDependencyDialog(event: Event, scriptId: number) {
    event.stopPropagation();
    if (!this.auth.canEdit()) return;

    const targetScript = this.scripts().find((script) => script.id === scriptId);
    if (!targetScript) return;

    this.dependencyTargetScriptId = scriptId;
    this.dependencyDraftIds = [...(targetScript.dependencies || [])];
    this.savingDependencies = false;
    this.showDependencyDialog = true;
  }

  openDependencyMapDialog(event: Event, scriptId: number) {
    event.stopPropagation();
    this.dependencyMapScriptId = scriptId;
    this.showDependencyMapDialog = true;
  }

  closeDependencyMapDialog() {
    this.showDependencyMapDialog = false;
    this.dependencyMapScriptId = null;
  }

  editDependencyMapScript(event: Event) {
    event.stopPropagation();
    const scriptId = this.dependencyMapScriptId;
    if (!scriptId) return;
    this.showDependencyMapDialog = false;
    this.openDependencyDialog(event, scriptId);
  }

  closeDependencyDialog() {
    if (this.savingDependencies) return;
    this.showDependencyDialog = false;
    this.dependencyTargetScriptId = null;
    this.dependencyDraftIds = [];
  }

  isDependencyDraftSelected(scriptId: number): boolean {
    return this.dependencyDraftIds.includes(scriptId);
  }

  toggleDependencyDraft(scriptId: number, checked: boolean) {
    const next = new Set(this.dependencyDraftIds);
    if (checked) {
      next.add(scriptId);
    } else {
      next.delete(scriptId);
    }
    this.dependencyDraftIds = Array.from(next);
  }

  saveDependencyDialog() {
    const targetScript = this.dependencyTargetScript;
    if (!targetScript) {
      this.closeDependencyDialog();
      return;
    }

    const dependencyIds = this.dependencyDraftIds
      .map((id) => Number(id))
      .filter((id) => Number.isInteger(id) && id > 0 && id !== targetScript.id);
    this.savingDependencies = true;

    this.scriptService.updateScriptDependencies(targetScript.id, dependencyIds).subscribe({
      next: () => {
        this.savingDependencies = false;
        this.showDependencyDialog = false;
        this.dependencyTargetScriptId = null;
        this.dependencyDraftIds = [];

        this.scripts.update((list) => list.map((script) => (
          script.id === targetScript.id
            ? { ...script, dependencies: [...dependencyIds], dependencyCount: dependencyIds.length }
            : script
        )));
        this.recalculateDependentCounts();

        this.messageService.add({
          severity: 'success',
          summary: 'Dependencies Updated',
          detail: `"${targetScript.name}" now has ${dependencyIds.length} prerequisite script${dependencyIds.length === 1 ? '' : 's'}.`,
        });
      },
      error: (error) => {
        this.savingDependencies = false;
        const cycleLabels = Array.isArray(error?.error?.cycleLabels)
          ? error.error.cycleLabels.join(' -> ')
          : '';
        const detail = cycleLabels
          ? `Circular dependency: ${cycleLabels}`
          : (error?.error?.error || 'Failed to update script dependencies.');

        this.messageService.add({
          severity: 'error',
          summary: 'Dependency Update Failed',
          detail,
        });
      },
    });
  }

  // ---- Run Confirmation ----

  openRunConfirm() {
    const selectedIds = this.selectedScripts.map((script) => script.id);
    const plan = this.computeLocalDependencyPlan(selectedIds);

    this.runName = `Run ${new Date().toISOString().replace('T', ' ').substring(0, 19)}`;
    this.executionEnvironment = 'local';
    this.plannedScriptOrderIds = plan.orderedScriptIds.length > 0 ? plan.orderedScriptIds : selectedIds;
    this.autoIncludedDependencyIds = plan.autoIncludedDependencyIds;
    this.dependencyCyclePathIds = plan.cyclePath;
    this.environmentCheck.set(null);
    this.targetAcknowledged = false;
    this.runOptions.set(RunOptions.load(this.auth.user()?.email));
    this.showRunConfirm = true;
    this.checkEnvironment();
  }

  /** The chosen target answered, or the runner's own default is used. */
  get runTargetReady(): boolean {
    return !this.checkingEnvironment() && ['reachable', 'not-selected'].includes(this.environmentCheck()?.status || '');
  }

  confirmAndRun() {
    const status = this.environmentCheck()?.status;
    if (!this.targetAcknowledged || this.checkingEnvironment() || !status || !['reachable','not-selected'].includes(status)) return;
    if (this.hasDependencyCycleInSelection) {
      this.messageService.add({
        severity: 'error',
        summary: 'Dependency Cycle Detected',
        detail: this.dependencyCyclePathLabel || 'Please resolve circular script dependencies before running.',
      });
      return;
    }
    if (!this.acceptRunOptions()) return;
    this.showRunConfirm = false;
    this.executeRun();
  }

  /** Remembers the browsers and email choice, or says what is missing. */
  private acceptRunOptions(): boolean {
    const problem = RunOptions.problem(this.runOptions());
    if (problem) this.messageService.add({ severity: 'warn', summary: 'Email the result', detail: problem });
    else RunOptions.save(this.runOptions());
    return !problem;
  }

  checkEnvironment(): void {
    this.environmentCheck.set(null);
    this.targetAcknowledged = false;
    this.checkingEnvironment.set(true);
    this.executionService.checkEnvironment(this.target).subscribe({
      next: result => { this.checkingEnvironment.set(false); this.environmentCheck.set(result); },
      error: error => {
        this.checkingEnvironment.set(false);
        this.environmentCheck.set({status:'error',message:error?.error?.error || 'Could not check the selected environment.'});
      },
    });
  }

  targetChanged(target: string): void {
    this.target = target;
    this.checkEnvironment();
  }

  cancelRunConfirm() {
    this.showRunConfirm = false;
    this.plannedScriptOrderIds = [];
    this.autoIncludedDependencyIds = [];
    this.dependencyCyclePathIds = [];
  }

  // ---- Run Execution ----

  runSelected() {
    this.openRunConfirm();
  }

  private executeRun() {
    if (!this.auth.canEdit()) return;
    const selectedScriptIds = this.selectedScripts.map((script) => script.id);
    if (selectedScriptIds.length === 0) return;

    const localPlan = this.computeLocalDependencyPlan(selectedScriptIds);
    if (localPlan.cyclePath.length > 0) {
      this.messageService.add({
        severity: 'error',
        summary: 'Dependency Cycle Detected',
        detail: localPlan.cyclePath.map((id) => this.getScriptNameById(id)).join(' -> '),
      });
      return;
    }

    const optimisticTotalScripts = localPlan.orderedScriptIds.length > 0
      ? localPlan.orderedScriptIds.length
      : selectedScriptIds.length;
    this.plannedScriptOrderIds = localPlan.orderedScriptIds.length > 0
      ? localPlan.orderedScriptIds
      : selectedScriptIds;
    this.autoIncludedDependencyIds = localPlan.autoIncludedDependencyIds;
    this.dependencyCyclePathIds = [];

    this.running.set(true);
    this.runValidationIssues.set([]);
    this.logs.set([]);
    this.runStatus.set('running');
    this.startTimer();

    // Initialize progress tracking
    this.totalExecutionScripts.set(optimisticTotalScripts);
    this.completedScripts.set(0);
    this.executionProgress.set(0);
    this.currentExecutingScript.set('');
    this.artifacts.set([]);
    this.latestRunDetails.set(null);

    this.executionService.runScripts(selectedScriptIds, this.runName || undefined, this.executionEnvironment, {
      mode: this.executionMode, headless: this.headless, target: this.target, continueOnFailure: this.continueOnFailure,
      suiteId: this.suiteIdForSelection(selectedScriptIds), ...this.runOptions(),
    }).subscribe({
      next: (res) => {
        const backendResolvedIds = Array.isArray(res.resolvedScriptIds) ? res.resolvedScriptIds : [];
        const resolvedScriptIds = backendResolvedIds.length > 0
          ? backendResolvedIds
          : this.plannedScriptOrderIds;
        const backendAutoDependencyIds = Array.isArray(res.autoIncludedDependencyIds)
          ? res.autoIncludedDependencyIds
          : this.autoIncludedDependencyIds;
        const totalScripts = Number.isFinite(res.totalScripts) && res.totalScripts > 0
          ? res.totalScripts
          : (resolvedScriptIds.length > 0 ? resolvedScriptIds.length : optimisticTotalScripts);

        this.totalExecutionScripts.set(totalScripts);
        this.plannedScriptOrderIds = resolvedScriptIds.length > 0 ? resolvedScriptIds : this.plannedScriptOrderIds;
        this.autoIncludedDependencyIds = backendAutoDependencyIds;

        this.currentRunId.set(res.runId);
        if (res.queuePosition) this.runStatus.set('queued');
        this.messageService.add({
          severity: 'info',
          summary: res.queuePosition ? 'Execution Queued' : 'Execution Started',
          detail: res.queuePosition
            ? `Number ${res.queuePosition} in the queue. It starts by itself, so you can leave this page.`
            : `Running ${totalScripts} script(s).`,
        });
        this.logs.update(l => [...l, res.queuePosition
          ? `▶ Run #${res.runId} is number ${res.queuePosition} in the queue. It starts when the runs ahead of it finish.`
          : `▶ Execution started (Run #${res.runId})`]);
        this.logs.update(l => [...l, `  ${totalScripts} script(s) selected.`]);
        if (backendAutoDependencyIds.length > 0) {
          const dependencyNamePreview = backendAutoDependencyIds
            .slice(0, 4)
            .map((id) => this.getScriptNameById(id))
            .join(', ');
          const remainingCount = backendAutoDependencyIds.length - Math.min(backendAutoDependencyIds.length, 4);
          const suffix = remainingCount > 0 ? ` (+${remainingCount} more)` : '';

          this.logs.update(l => [
            ...l,
            `  Auto-included dependencies (${backendAutoDependencyIds.length}): ${dependencyNamePreview}${suffix}`,
          ]);
        }
        this.logs.update(l => [...l, '']);

        if (backendAutoDependencyIds.length > 0) {
          this.messageService.add({
            severity: 'info',
            summary: 'Dependencies Auto-Included',
            detail: `${backendAutoDependencyIds.length} prerequisite script${backendAutoDependencyIds.length === 1 ? '' : 's'} were added automatically.`,
          });
        }

        if (this.runOptions().parallel > 1 && totalScripts > 1) {
          this.running.set(false);
          this.stopTimer();
          this.router.navigate(['/parallel'], { queryParams: { run: res.runId } });
          return;
        }

        this.executionService.connectToRun(res.runId);

        this.clearExecutionCheckInterval();
        this.executionCheckInterval = setInterval(() => {
          const serviceLogs = this.executionService.liveLogs();
          if (serviceLogs.length > 0) {
            const newLines = serviceLogs.map(l => l.message);
            this.logs.update(existing => [...existing, ...newLines]);
            this.executionService.liveLogs.set([]);

            if (this.autoScroll) {
              setTimeout(() => this.scrollToBottom(), 50);
            }

          }
          const details = this.executionService.liveRun();
          if (details?.id === res.runId) {
            this.latestRunDetails.set(details);
            this.runStatus.set(details.status);
            const done = (details.results || []).filter(r => ['passed','failed','skipped','error'].includes(r.status)).length;
            this.completedScripts.set(done);
            this.executionProgress.set(Math.round(100 * done / Math.max(1, details.totalScripts)));
            const activeId = details.runMetadata?.activeScriptId;
            this.currentExecutingScript.set(activeId ? this.getScriptNameById(activeId) : '');
          }
          const status = this.executionService.activeRunStatus();
          if (status && !this.isActiveExecutionStatus(status)) {
            this.completeCurrentExecution(status, res.runId);
          }
        }, 500);
      },
      error: (err) => {
        this.runValidationIssues.set(Array.isArray(err?.error?.issues) ? err.error.issues : []);
        this.logs.update(l => [...l, `✗ Error: ${err.error?.error || err.error?.message || 'Failed to start execution'}`]);
        this.running.set(false);
        this.runStatus.set('error');
        this.stopTimer();
        this.executionProgress.set(0);
        this.messageService.add({ severity: 'error', summary: 'Execution Failed', detail: err.error?.error || err.error?.message || 'Failed to start execution' });
      },
    });
  }

  stopExecution() {
    if (!this.auth.canEdit()) return;
    const runId = this.currentRunId();
    if (!runId) return;

    this.executionService.stopRun(runId).subscribe({
      next: () => {
        this.logs.update(l => [...l, '', '⏹ Execution stopped by user']);
        this.running.set(false);
        this.runStatus.set('stopped');
        this.stopTimer();
        this.executionService.disconnectFromRun();
        this.clearExecutionCheckInterval();
        this.messageService.add({ severity: 'warn', summary: 'Execution Stopped', detail: 'The test run was manually stopped' });
      },
      error: () => {
        this.logs.update(l => [...l, '✗ Failed to stop execution']);
        this.messageService.add({ severity: 'error', summary: 'Failed to Stop', detail: 'Could not stop the test run' });
      },
    });
  }

  clearLogs() {
    this.logs.set([]);
    this.running.set(false);
    this.runStatus.set('');
    this.currentRunId.set(null);
    this.clearExecutionCheckInterval();
    this.elapsedSeconds = 0;
    this.artifacts.set([]);
    this.latestRunDetails.set(null);
    this.plannedScriptOrderIds = [];
    this.autoIncludedDependencyIds = [];
    this.dependencyCyclePathIds = [];
  }

  // ---- Artifacts & Completion ----
  
  viewRunDetails() {
    if (this.currentRunId()) {
      this.router.navigate(['/run', this.currentRunId()]);
    }
  }

  canViewDetailedReport(): boolean {
    const runId = this.currentRunId();
    if (!runId || this.running()) {
      return false;
    }

    return ['passed', 'failed', 'completed', 'stopped', 'error'].includes(this.runStatus());
  }
  
  downloadArtifact(artifact: ExecutionArtifact) {
    this.executionService.downloadArtifactBlob(artifact.id, artifact.fileName);
  }
  
  downloadAllArtifacts() {
    this.artifacts().forEach((artifact, index) => {
      setTimeout(() => {
        this.downloadArtifact(artifact);
      }, index * 500); // Stagger downloads slightly
    });
  }

  openMailArtifactsDialog() {
    const runId = this.currentRunId();
    const artifacts = this.artifacts();
    if (!runId || artifacts.length === 0) {
      this.messageService.add({ severity: 'warn', summary: 'No Artifacts', detail: 'There are no artifacts available to mail yet.' });
      return;
    }

    this.mailArtifactIds = artifacts.map((artifact) => artifact.id);
    this.mailRecipients = '';
    this.mailSubject = `Noesis artifacts for Run #${runId}`;
    this.mailMessage = 'Please find the selected execution artifacts attached.';
    this.mailingArtifacts = false;
    this.showMailArtifactsDialog = true;
  }

  closeMailArtifactsDialog() {
    if (this.mailingArtifacts) return;
    this.showMailArtifactsDialog = false;
  }

  isMailArtifactSelected(artifactId: number): boolean {
    return this.mailArtifactIds.includes(artifactId);
  }

  toggleMailArtifact(artifactId: number, checked: boolean) {
    const next = new Set(this.mailArtifactIds);
    if (checked) {
      next.add(artifactId);
    } else {
      next.delete(artifactId);
    }
    this.mailArtifactIds = Array.from(next);
  }

  toggleAllMailArtifacts() {
    const artifacts = this.artifacts();
    this.mailArtifactIds = this.mailArtifactIds.length === artifacts.length
      ? []
      : artifacts.map((artifact) => artifact.id);
  }

  get selectedMailArtifactCount(): number {
    return this.mailArtifactIds.length;
  }

  get mailRecipientList(): string[] {
    return this.mailRecipients
      .split(/[,\n;]/)
      .map((recipient) => recipient.trim())
      .filter(Boolean);
  }

  sendArtifactMail() {
    const runId = this.currentRunId();
    if (!runId) return;

    const recipients = this.mailRecipientList;
    const invalidRecipient = recipients.find((email) => !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email));
    if (recipients.length === 0) {
      this.messageService.add({ severity: 'warn', summary: 'Recipients Required', detail: 'Enter at least one email address.' });
      return;
    }
    if (invalidRecipient) {
      this.messageService.add({ severity: 'error', summary: 'Invalid Email', detail: invalidRecipient });
      return;
    }
    if (this.mailArtifactIds.length === 0) {
      this.messageService.add({ severity: 'warn', summary: 'Artifacts Required', detail: 'Select at least one artifact to attach.' });
      return;
    }

    this.mailingArtifacts = true;
    this.executionService.mailArtifacts(runId, {
      recipients,
      artifactIds: this.mailArtifactIds,
      subject: this.mailSubject.trim() || undefined,
      message: this.mailMessage.trim() || undefined,
    }).subscribe({
      next: (response) => {
        this.mailingArtifacts = false;
        this.showMailArtifactsDialog = false;
        this.messageService.add({
          severity: 'success',
          summary: 'Artifacts Mailed',
          detail: response.message || 'Selected artifacts were mailed successfully.',
        });
      },
      error: (error) => {
        this.mailingArtifacts = false;
        this.messageService.add({
          severity: 'error',
          summary: 'Mail Failed',
          detail: error?.error?.error || 'Could not mail artifacts.',
        });
      },
    });
  }

  getRunStatusSeverity(status: string): 'success' | 'danger' | 'warn' | 'info' | 'secondary' | 'contrast' {
    switch ((status || '').toLowerCase()) {
      case 'passed':
      case 'completed':
        return 'success';
      case 'failed':
      case 'error':
        return 'danger';
      case 'running':
        return 'warn';
      case 'stopped':
        return 'secondary';
      default:
        return 'info';
    }
  }

  getRunMetadataValue(field: keyof NonNullable<ExecutionRun['runMetadata']>): string {
    const metadata = this.latestRunDetails()?.runMetadata;
    const value = metadata?.[field];
    if (value === null || value === undefined || value === '') {
      return '-';
    }

    return String(value);
  }

  getArtifactsByType(type: string): ExecutionArtifact[] {
    const expected = (type || '').trim().toLowerCase();
    return this.artifacts().filter((artifact) => String(artifact.artifactType || '').toLowerCase() === expected);
  }

  formatBytes(value?: number): string {
    if (!value || value <= 0) return '-';
    if (value < 1024) return `${value} B`;
    const kb = value / 1024;
    if (kb < 1024) return `${kb.toFixed(1)} KB`;
    const mb = kb / 1024;
    return `${mb.toFixed(2)} MB`;
  }

  // ---- Timer ----

  private startTimer() {
    this.elapsedSeconds = 0;
    this.stopTimer();
    this.timerInterval = setInterval(() => {
      if (this.runStatus() !== 'queued') this.elapsedSeconds++;
    }, 1000);
  }

  private stopTimer() {
    if (this.timerInterval) {
      clearInterval(this.timerInterval);
      this.timerInterval = null;
    }
  }

  formatElapsed(seconds: number): string {
    const m = Math.floor(seconds / 60);
    const s = seconds % 60;
    return `${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}`;
  }

  // ---- Download Logs ----

  downloadLogs() {
    const content = this.logs().join('\n');
    const blob = new Blob([content], { type: 'text/plain' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    const runId = this.currentRunId();
    a.download = `execution-log${runId ? '-run-' + runId : ''}-${new Date().toISOString().split('T')[0]}.txt`;
    a.click();
    URL.revokeObjectURL(url);
    this.messageService.add({ severity: 'info', summary: 'Downloaded', detail: 'Log file saved' });
  }

  // ---- Schedule Dialog ----

  openScheduleDialog() {
    this.scheduleName = `Scheduled ${this.selectedCount} script(s)`;
    this.scheduleType = 'recurring';
    this.scheduleDate = null;
    this.minScheduleDate = new Date();
    this.scheduleCron = '';
    this.scheduleDescription = '';
    this.scheduleEnvironment = 'local';
    this.selectedPreset = null;
    this.savingSchedule = false;
    this.runOptions.set(RunOptions.load(this.auth.user()?.email));
    this.showScheduleDialog = true;
  }

  selectCronPreset(preset: CronPreset) {
    this.selectedPreset = preset;
    this.scheduleCron = preset.cron;
  }

  getCronDescription(): string {
    if (this.selectedPreset && this.selectedPreset.cron === this.scheduleCron) {
      return this.selectedPreset.description;
    }
    if (!this.scheduleCron) return '';
    const found = this.cronPresets.find(p => p.cron === this.scheduleCron);
    return found ? found.description : `Custom: ${this.scheduleCron}`;
  }

  saveSchedule() {
    if (!this.scheduleName.trim()) {
      this.messageService.add({ severity: 'warn', summary: 'Missing Fields', detail: 'Name is required' });
      return;
    }

    let cronExpr = this.scheduleCron.trim();
    let isOneTime = false;

    if (this.scheduleType === 'once') {
      if (!this.scheduleDate) {
        this.messageService.add({ severity: 'warn', summary: 'Missing Fields', detail: 'Please select a date and time' });
        return;
      }
      isOneTime = true;
      const d = this.scheduleDate;
      cronExpr = `${d.getMinutes()} ${d.getHours()} ${d.getDate()} ${d.getMonth() + 1} *`;
    } else {
      if (!cronExpr) {
        this.messageService.add({ severity: 'warn', summary: 'Missing Fields', detail: 'Cron expression is required' });
        return;
      }
    }

    if (!this.acceptRunOptions()) return;

    this.savingSchedule = true;
    const scriptIds = this.selectedScripts.map(s => s.id);
    const suiteId = this.suiteIdForSelection(scriptIds);

    this.executionService.createSchedule({
      name: this.scheduleName.trim(),
      scriptIds: suiteId ? undefined : scriptIds,
      suiteId,
      cronExpression: cronExpr,
      environment: this.scheduleEnvironment,
      description: this.scheduleDescription.trim() || undefined,
      isOneTime,
      mode: this.executionMode,
      target: this.target,
      headless: this.headless,
      continueOnFailure: this.continueOnFailure,
      ...this.runOptions(),
    }).subscribe({
      next: (created) => {
        this.savingSchedule = false;
        this.showScheduleDialog = false;
        this.messageService.add({
          severity: 'success',
          summary: 'Schedule Created',
          detail: `"${created.name}" scheduled — ${this.getCronDescription()}`,
        });
        this.loadSchedules();
      },
      error: (err) => {
        this.savingSchedule = false;
        this.messageService.add({
          severity: 'error',
          summary: 'Failed',
          detail: err.error?.error || 'Could not create schedule',
        });
      },
    });
  }

  // ---- Scheduled Runs Panel ----

  toggleSchedulesPanel() {
    this.showSchedulesPanel = !this.showSchedulesPanel;
    if (this.showSchedulesPanel) {
      this.loadSchedules();
    }
  }

  loadSchedules() {
    this.loadingSchedules = true;
    this.executionService.getSchedules().subscribe({
      next: (data) => {
        this.schedules.set(data);
        this.loadingSchedules = false;
      },
      error: () => {
        this.loadingSchedules = false;
      },
    });
  }

  toggleScheduleActive(schedule: ScheduledRun) {
    this.executionService.updateSchedule(schedule.id, { isActive: !schedule.isActive }).subscribe({
      next: () => {
        this.loadSchedules();
        this.messageService.add({
          severity: 'info',
          summary: schedule.isActive ? 'Schedule Paused' : 'Schedule Activated',
          detail: `"${schedule.name}" is now ${schedule.isActive ? 'paused' : 'active'}`,
        });
      },
      error: (err) => {
        this.messageService.add({ severity: 'error', summary: 'Error', detail: err.error?.error || 'Failed to update schedule' });
      },
    });
  }

  deleteSchedule(schedule: ScheduledRun) {
    this.executionService.deleteSchedule(schedule.id).subscribe({
      next: () => {
        this.loadSchedules();
        this.messageService.add({ severity: 'info', summary: 'Deleted', detail: `Schedule "${schedule.name}" removed` });
      },
      error: (err) => {
        this.messageService.add({ severity: 'error', summary: 'Error', detail: err.error?.error || 'Failed to delete schedule' });
      },
    });
  }

  formatDate(dateStr?: string): string {
    if (!dateStr) return '—';
    return new Date(dateStr).toLocaleString('en-US', {
      month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit',
    });
  }

  // ---- Helpers ----

  private scrollToBottom() {
    const el = this.logContainer?.nativeElement;
    if (el) el.scrollTop = el.scrollHeight;
  }

  private loadLatestRunDetails(runId: number): void {
    this.executionService.getRunDetails(runId).subscribe({
      next: (details) => this.latestRunDetails.set(details),
    });
  }

  private isActiveExecutionStatus(status: string): boolean {
    const normalized = status.toLowerCase();
    return normalized === 'queued' || normalized === 'running' || normalized === 'paused';
  }

  private normalizeFinalStatus(status: string): string {
    return status === 'completed' ? 'passed' : status;
  }

  private completeCurrentExecution(status: string, runId: number): void {
    const finalStatus = this.normalizeFinalStatus(status);
    if (!this.running() && this.runStatus() === finalStatus) return;

    this.running.set(false);
    this.runStatus.set(finalStatus);
    this.stopTimer();
    this.executionProgress.set(100);
    this.completedScripts.set(this.totalExecutionScripts());
    this.currentExecutingScript.set('');
    this.executionService.disconnectFromRun();
    this.clearExecutionCheckInterval();

    if (finalStatus === 'passed' || finalStatus === 'failed') {
      const logText = this.logs().join('\n');
      const passedMatch = logText.match(/(\d+)\s+passed/i);
      const failedMatch = logText.match(/(\d+)\s+failed/i);
      const passed = passedMatch ? parseInt(passedMatch[1], 10) : (finalStatus === 'passed' ? this.totalExecutionScripts() : 0);
      const plannedTotal = this.totalExecutionScripts();
      const failed = failedMatch ? parseInt(failedMatch[1], 10) : Math.max(plannedTotal - passed, 0);
      const total = Math.max(passed + failed, plannedTotal);
      this.messageService.add({ severity: finalStatus === 'failed' ? 'error' : 'success', summary: 'Execution Completed', detail: `Total: ${total}, Passed: ${passed}, Failed: ${failed}` });

      const readyArtifacts = this.executionService.artifactsReady();
      if (readyArtifacts.length > 0) {
        this.artifacts.set(readyArtifacts);
      } else {
        this.executionService.getArtifacts(runId).subscribe(data => this.artifacts.set(data));
        setTimeout(() => this.executionService.getArtifacts(runId).subscribe(data => this.artifacts.set(data)), 2000);
      }

      this.loadLatestRunDetails(runId);
      setTimeout(() => this.loadLatestRunDetails(runId), 1000);
    } else if (finalStatus === 'error') {
      this.messageService.add({ severity: 'error', summary: 'Execution Failed', detail: 'An error occurred during execution' });
      this.loadLatestRunDetails(runId);
    } else if (finalStatus === 'stopped') {
      this.messageService.add({ severity: 'warn', summary: 'Execution Stopped', detail: 'The execution was manually stopped' });
      this.loadLatestRunDetails(runId);
    } else if (finalStatus === 'paused') {
      this.messageService.add({ severity: 'info', summary: 'Execution Paused', detail: 'The execution is paused and can be resumed from Running Now.' });
      this.loadLatestRunDetails(runId);
    }
  }

  getCategoryName(catId: number): string {
    return this.categories().find(c => c.id === catId)?.name || 'Unknown';
  }

  private clearExecutionCheckInterval() {
    if (this.executionCheckInterval) {
      clearInterval(this.executionCheckInterval);
      this.executionCheckInterval = null;
    }
  }

  getScriptNameById(scriptId: number): string {
    return this.scripts().find((script) => script.id === scriptId)?.name || `Script #${scriptId}`;
  }

  private recalculateDependentCounts() {
    this.scripts.update((list) => {
      const dependentCountById = new Map<number, number>();

      for (const script of list) {
        const uniqueDependencies = Array.from(new Set(script.dependencies || []))
          .filter((dependencyId) => Number.isInteger(dependencyId) && dependencyId > 0 && dependencyId !== script.id);

        for (const dependencyId of uniqueDependencies) {
          dependentCountById.set(dependencyId, (dependentCountById.get(dependencyId) || 0) + 1);
        }
      }

      return list.map((script) => {
        const dependencyIds = Array.from(new Set(script.dependencies || []))
          .filter((dependencyId) => Number.isInteger(dependencyId) && dependencyId > 0 && dependencyId !== script.id);

        return {
          ...script,
          dependencies: dependencyIds,
          dependencyCount: dependencyIds.length,
          dependentCount: dependentCountById.get(script.id) || 0,
        };
      });
    });
  }

  private computeLocalDependencyPlan(selectedScriptIdsRaw: number[]): {
    orderedScriptIds: number[];
    autoIncludedDependencyIds: number[];
    cyclePath: number[];
  } {
    const selectedScriptIds = Array.from(
      new Set(
        selectedScriptIdsRaw
          .map((id) => Number(id))
          .filter((id) => Number.isInteger(id) && id > 0)
      )
    );
    if (selectedScriptIds.length === 0) {
      return {
        orderedScriptIds: [],
        autoIncludedDependencyIds: [],
        cyclePath: [],
      };
    }

    const scripts = this.scripts();
    const dependencyMap = new Map<number, number[]>();
    for (const script of scripts) {
      const dependencyIds = Array.from(new Set(script.dependencies || []))
        .filter((dependencyId) => Number.isInteger(dependencyId) && dependencyId > 0 && dependencyId !== script.id);
      dependencyMap.set(script.id, dependencyIds);
    }
    for (const selectedId of selectedScriptIds) {
      if (!dependencyMap.has(selectedId)) {
        dependencyMap.set(selectedId, []);
      }
    }

    const selectedPriority = new Map<number, number>();
    selectedScriptIds.forEach((id, index) => selectedPriority.set(id, index));
    const comparator = (a: number, b: number): number => {
      const aPriority = selectedPriority.has(a) ? selectedPriority.get(a)! : Number.MAX_SAFE_INTEGER;
      const bPriority = selectedPriority.has(b) ? selectedPriority.get(b)! : Number.MAX_SAFE_INTEGER;
      if (aPriority !== bPriority) {
        return aPriority - bPriority;
      }
      return a - b;
    };

    const state = new Map<number, 0 | 1 | 2>();
    const stack: number[] = [];
    const stackIndex = new Map<number, number>();
    let cyclePath: number[] = [];

    const detectCycle = (scriptId: number): boolean => {
      state.set(scriptId, 1);
      stackIndex.set(scriptId, stack.length);
      stack.push(scriptId);

      const dependencyIds = [...(dependencyMap.get(scriptId) || [])].sort(comparator);
      for (const dependencyId of dependencyIds) {
        if (!dependencyMap.has(dependencyId)) {
          dependencyMap.set(dependencyId, []);
        }

        const depState = state.get(dependencyId) || 0;
        if (depState === 0) {
          if (detectCycle(dependencyId)) {
            return true;
          }
        } else if (depState === 1) {
          const cycleStartIndex = stackIndex.get(dependencyId) ?? 0;
          cyclePath = [...stack.slice(cycleStartIndex), dependencyId];
          return true;
        }
      }

      stack.pop();
      stackIndex.delete(scriptId);
      state.set(scriptId, 2);
      return false;
    };

    for (const selectedId of selectedScriptIds) {
      if ((state.get(selectedId) || 0) === 0 && detectCycle(selectedId)) {
        return {
          orderedScriptIds: [],
          autoIncludedDependencyIds: [],
          cyclePath,
        };
      }
    }

    const visited = new Set<number>();
    const orderedScriptIds: number[] = [];
    const visit = (scriptId: number): void => {
      if (visited.has(scriptId)) return;
      visited.add(scriptId);

      const dependencyIds = [...(dependencyMap.get(scriptId) || [])].sort(comparator);
      for (const dependencyId of dependencyIds) {
        visit(dependencyId);
      }

      orderedScriptIds.push(scriptId);
    };

    for (const selectedId of selectedScriptIds) {
      visit(selectedId);
    }

    const selectedSet = new Set<number>(selectedScriptIds);
    const autoIncludedDependencyIds = orderedScriptIds.filter((id) => !selectedSet.has(id));

    return {
      orderedScriptIds,
      autoIncludedDependencyIds,
      cyclePath: [],
    };
  }

  private loadRegistryData() {
    this.loading.set(true);

    this.scriptService.getCategories().subscribe({
      next: (data) => this.categories.set(data),
    });

    this.scriptService.getScripts().subscribe({
      next: (data) => {
        const previouslySelected = new Set(
          this.scripts()
            .filter((script) => script.selected)
            .map((script) => script.id)
        );

        this.scripts.set(
          data
            .filter((script) => script.isActive)
            .map((script) => {
              const dependencyIds = Array.from(new Set(script.dependencies || []))
                .map((id) => Number(id))
                .filter((id) => Number.isInteger(id) && id > 0 && id !== script.id);

              return {
                ...script,
                selected: previouslySelected.has(script.id),
                dependencies: dependencyIds,
                dependencyCount: typeof script.dependencyCount === 'number' ? script.dependencyCount : dependencyIds.length,
                dependentCount: typeof script.dependentCount === 'number' ? script.dependentCount : 0,
              };
            })
        );
        this.recalculateDependentCounts();
        this.applyQuerySelection();
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }

  pauseExecution() {
    if (!this.auth.canEdit()) return;
    const runId = this.currentRunId();
    if (!runId) return;

    this.executionService.pauseRun(runId).subscribe({
      next: () => {
        this.logs.update(l => [...l, '', 'Pause requested. Waiting for the next scenario step.']);
        this.messageService.add({ severity: 'info', summary: 'Pause requested', detail: 'The current top-level step will finish before the scenario pauses.' });
      },
      error: () => {
        this.logs.update(l => [...l, '✗ Failed to pause execution']);
        this.messageService.add({ severity: 'error', summary: 'Failed to Pause', detail: 'Could not pause the test run' });
      },
    });
  }

  resumeExecution() {
    if (!this.auth.canEdit()) return;
    const runId = this.currentRunId();
    if (!runId) return;

    this.executionService.resumeRun(runId).subscribe({
      next: () => {
        this.logs.update(l => [...l, '', '▶ Execution resumed by user']);
        this.runStatus.set('running');
        this.running.set(true);
        this.messageService.add({ severity: 'success', summary: 'Execution Resumed', detail: 'The Playwright session is continuing from its checkpoint.' });
      },
      error: err => {
        this.logs.update(l => [...l, '✗ Failed to resume execution']);
        this.messageService.add({ severity: 'error', summary: 'Failed to Resume', detail: err.error?.error || 'Could not resume the test run' });
      },
    });
  }

  editPausedScenario(): void {
    const scriptId = this.latestRunDetails()?.runMetadata?.activeScriptId;
    if (scriptId && this.runStatus() === 'paused') {
      this.router.navigate(['/scripts',scriptId,'configuration'], { queryParams: { pausedRun: this.currentRunId() } });
    }
  }

  private applyQuerySelection(): void {
    if (this.querySelectionApplied) return;
    const params = this.route.snapshot.queryParamMap;
    const rawSelect = params.get('select') || '';
    const selectedIds = [...new Set(rawSelect
      .split(',')
      .map((value) => Number(value.trim()))
      .filter((id) => Number.isInteger(id) && id > 0))];
    if (selectedIds.length === 0) return;

    this.querySelectionApplied = true;
    const suiteId = Number(params.get('suiteId'));
    if (Number.isInteger(suiteId) && suiteId > 0) {
      const available = new Set(this.scripts().map(script => script.id));
      if (selectedIds.some(id => !available.has(id))) {
        this.messageService.add({severity: 'warn', summary: 'Suite needs review', detail: 'One or more saved scenarios are unavailable. Review the suite before running it.'});
        return;
      }
      this.requestedSuiteId = suiteId;
    }
    this.requestedScriptIds = selectedIds;
    const selectedSet = new Set(selectedIds);
    this.scripts.update((list) => list.map((script) => ({ ...script, selected: selectedSet.has(script.id) })));

    const requestedName = params.get('runName');
    if (requestedName && requestedName.trim()) {
      this.runName = requestedName.trim();
    }
    if (params.get('confirm') === '1') {
      setTimeout(() => {
        this.openRunConfirm();
        if (requestedName && requestedName.trim()) {
          this.runName = requestedName.trim();
        }
      });
    }
  }
}
