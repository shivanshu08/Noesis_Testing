import { Component, computed, effect, inject, input, output, signal, untracked } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { ButtonModule } from 'primeng/button';
import { DialogModule } from 'primeng/dialog';
import { firstValueFrom } from 'rxjs';
import { ExecutionLane, ScenarioValidationIssue, ScriptConfigurationEditableFile } from '../../models/interfaces';
import { ExecutionService } from '../../services/execution.service';
import { ScriptService } from '../../services/script.service';
import { ValidationIssues } from '../validation-issues/validation-issues';

interface Draft {
  content: string;
  original: string;
  lastModifiedAt: string | null;
}

/** Edits the YAML and JSON of a paused script and continues it from the step where it stopped. */
@Component({
  selector: 'app-live-editor',
  imports: [FormsModule, ButtonModule, DialogModule, ValidationIssues],
  templateUrl: './live-editor.html',
  styleUrl: './live-editor.scss',
})
export class LiveEditor {
  private readonly scripts = inject(ScriptService);
  private readonly execution = inject(ExecutionService);

  readonly runId = input.required<number>();
  readonly lane = input.required<ExecutionLane>();
  /** The other live scripts of the run, which may use the same data. */
  readonly others = input<ExecutionLane[]>([]);
  readonly closed = output<void>();
  readonly continued = output<void>();

  readonly files = signal<ScriptConfigurationEditableFile[]>([]);
  readonly drafts = signal<Record<string, Draft>>({});
  readonly selected = signal('');
  readonly loading = signal(true);
  readonly busy = signal(false);
  readonly problem = signal('');
  readonly note = signal('');
  readonly issues = signal<ScenarioValidationIssue[]>([]);
  /** The browser kept its old copy of a value, so the person chooses whether to go on with that copy. */
  readonly dataRejected = signal(false);
  /** Another running script reads the file, so that script has to pause first. */
  readonly inUse = signal(false);
  readonly confirmClose = signal(false);

  readonly draft = computed(() => this.drafts()[this.selected()]);
  readonly changed = computed(() => Object.entries(this.drafts()).filter(([, draft]) => draft.content !== draft.original).map(([path]) => path));
  readonly runningOthers = computed(() => this.others().filter(lane => lane.status === 'running' && lane.pauseSupported));
  readonly scriptId = computed(() => this.lane().scriptId);

  constructor() {
    effect(() => {
      const scriptId = this.scriptId();
      untracked(() => this.open(scriptId));
    });
  }

  select(path: string): void {
    this.selected.set(path);
    if (this.drafts()[path]) return;
    this.loading.set(true);
    this.scripts.getScriptConfigurationFileContent(this.scriptId(), path).subscribe({
      next: file => {
        const content = file.content || '';
        this.drafts.update(drafts => ({ ...drafts, [path]: { content, original: content, lastModifiedAt: file.lastModifiedAt ?? null } }));
        this.loading.set(false);
      },
      error: (error: HttpErrorResponse) => {
        this.loading.set(false);
        this.problem.set(this.message(error, 'Could not open this file.'));
      },
    });
  }

  type(content: string): void {
    const path = this.selected();
    this.drafts.update(drafts => ({ ...drafts, [path]: { ...drafts[path], content } }));
    this.confirmClose.set(false);
    this.dataRejected.set(false);
    this.inUse.set(false);
    this.issues.set([]);
    this.problem.set('');
    this.note.set('');
  }

  isChanged(path: string): boolean { return this.changed().includes(path); }

  async save(): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    if (await this.saveChanges()) this.note.set('Saved. The script is still paused.');
    this.busy.set(false);
  }

  async saveAndContinue(keepLoadedData = false): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    if (await this.saveChanges()) {
      try {
        await firstValueFrom(this.execution.resumeRun(this.runId(), this.scriptId(), keepLoadedData));
        this.continued.emit();
      } catch (error) {
        this.dataRejected.set(error instanceof HttpErrorResponse && error.error?.reason === 'data');
        this.problem.set(this.message(error, 'Could not continue this script.'));
      }
    }
    this.busy.set(false);
  }

  /** Keeps the edits open while the scripts that share the data come to a stop. */
  async pauseOthers(): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    try {
      await Promise.all(this.runningOthers().map(lane => firstValueFrom(this.execution.pauseRun(this.runId(), lane.scriptId))));
      this.problem.set('');
      this.inUse.set(false);
      this.note.set('The other scripts stop before their next step. Save again in a moment, and use Continue all on the board afterwards.');
    } catch (error) {
      this.problem.set(this.message(error, 'Could not pause the other scripts.'));
    }
    this.busy.set(false);
  }

  close(): void {
    if (this.busy()) return;
    if (this.changed().length && !this.confirmClose()) this.confirmClose.set(true);
    else this.closed.emit();
  }

  /** Data files go first, because the scenario is checked against the data that is saved. */
  private async saveChanges(): Promise<boolean> {
    this.problem.set('');
    this.note.set('');
    this.issues.set([]);
    this.dataRejected.set(false);
    this.inUse.set(false);
    const isJson = (path: string) => path.toLowerCase().endsWith('.json');
    for (const path of this.changed().sort((a, b) => Number(isJson(b)) - Number(isJson(a)))) {
      const draft = this.drafts()[path];
      try {
        const saved = await firstValueFrom(this.scripts.updateScriptConfigurationFile(this.scriptId(), {
          path, content: draft.content, lastModifiedAt: draft.lastModifiedAt,
        }));
        this.drafts.update(drafts => ({ ...drafts, [path]: {
          ...drafts[path], original: draft.content, lastModifiedAt: saved.file?.lastModifiedAt ?? drafts[path].lastModifiedAt,
        } }));
      } catch (error) {
        this.selected.set(path);
        this.issues.set(error instanceof HttpErrorResponse && Array.isArray(error.error?.issues) ? error.error.issues : []);
        this.inUse.set(error instanceof HttpErrorResponse && error.error?.reason === 'in-use');
        this.problem.set(this.message(error, 'Could not save this file.'));
        return false;
      }
    }
    return true;
  }

  private open(scriptId: number): void {
    this.loading.set(true);
    this.scripts.getScriptConfiguration(scriptId).subscribe({
      next: detail => {
        const files = (detail.editableFiles || []).filter(file => file.existsOnDisk);
        this.files.set(files);
        const own = files.find(file => file.fileType === 'yaml') ?? files[0];
        if (own) this.select(own.path);
        else {
          this.loading.set(false);
          this.problem.set('This script has no YAML or JSON file that can be edited here.');
        }
      },
      error: (error: HttpErrorResponse) => {
        this.loading.set(false);
        this.problem.set(this.message(error, 'Could not load the files of this script.'));
      },
    });
  }

  private message(error: unknown, fallback: string): string {
    return (error instanceof HttpErrorResponse && error.error?.error) || fallback;
  }
}
