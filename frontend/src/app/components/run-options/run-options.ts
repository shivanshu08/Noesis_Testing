import { Component, computed, inject, input, model, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ResultMail } from '../../models/interfaces';
import { AuthService } from '../../services/auth.service';
import { ExecutionService } from '../../services/execution.service';

export interface RunOptionsValue {
  parallel: number;
  resultMail: ResultMail;
}

const STORAGE_KEY = 'noesis.run-options';
const EMAIL = /^[^\s@,;]+@[^\s@,;]+\.[^\s@,;]+$/;
const MAX_RECIPIENTS = 25;

/** How many browsers a run uses and who gets its result by email. Shared by the run and schedule dialogs. */
@Component({
  selector: 'app-run-options',
  imports: [FormsModule],
  templateUrl: './run-options.html',
  styleUrl: './run-options.scss',
})
export class RunOptions {
  private readonly auth = inject(AuthService);
  private readonly execution = inject(ExecutionService);
  private static nextId = 0;

  readonly value = model.required<RunOptionsValue>();
  /** Scripts in the selection. More browsers than scripts are never needed. */
  readonly scriptCount = input(1);

  readonly id = `run-options-${RunOptions.nextId++}`;
  readonly maxParallel = signal(4);
  readonly mailEnabled = signal(true);
  readonly people = signal<{ name: string; email: string }[]>([]);
  readonly address = signal('');
  readonly addressProblem = signal('');

  readonly browserChoices = computed(() => {
    const limit = Math.max(1, Math.min(this.maxParallel(), this.scriptCount()));
    return Array.from({ length: limit }, (_, index) => index + 1);
  });
  readonly browsers = computed(() => Math.min(this.value().parallel, this.browserChoices().length));
  readonly suggestions = computed(() => this.people().filter(person => !this.value().resultMail.recipients.includes(person.email.toLowerCase())));
  readonly occasions: { label: string; value: ResultMail['when'] }[] = [
    { label: 'Always', value: 'always' },
    { label: 'Only when it fails', value: 'failed' },
    { label: 'Only when it passes', value: 'passed' },
    { label: 'Never', value: 'never' },
  ];

  constructor() {
    this.execution.getOptions().subscribe({
      next: options => {
        this.maxParallel.set(options.maxParallel);
        this.mailEnabled.set(options.mailEnabled);
        this.people.set(options.people);
      },
      error: () => {},
    });
  }

  /** The last choice in this browser. The first time, the person who starts the run gets the result. */
  static load(ownEmail?: string): RunOptionsValue {
    const own = ownEmail && EMAIL.test(ownEmail) ? [ownEmail.toLowerCase()] : [];
    const fallback: RunOptionsValue = { parallel: 1, resultMail: { when: own.length ? 'always' : 'never', recipients: own, attachReports: true } };
    try {
      const saved = JSON.parse(localStorage.getItem(STORAGE_KEY) || 'null') as RunOptionsValue | null;
      if (!saved || !Array.isArray(saved.resultMail?.recipients)) return fallback;
      return {
        parallel: Math.max(1, Math.floor(Number(saved.parallel)) || 1),
        resultMail: {
          when: ['always', 'failed', 'passed', 'never'].includes(saved.resultMail.when) ? saved.resultMail.when : fallback.resultMail.when,
          recipients: saved.resultMail.recipients.filter(email => typeof email === 'string' && EMAIL.test(email)).slice(0, MAX_RECIPIENTS),
          attachReports: saved.resultMail.attachReports !== false,
        },
      };
    } catch {
      return fallback;
    }
  }

  static save(value: RunOptionsValue): void {
    try { localStorage.setItem(STORAGE_KEY, JSON.stringify(value)); } catch { /* Storage can be full or blocked. */ }
  }

  /** What is missing before the run can start, or an empty string. */
  static problem(value: RunOptionsValue): string {
    return value.resultMail.when !== 'never' && value.resultMail.recipients.length === 0
      ? 'Add at least one email address for the result, or choose Never.' : '';
  }

  setParallel(parallel: number): void {
    this.value.update(value => ({ ...value, parallel }));
  }

  setMail(change: Partial<ResultMail>): void {
    this.value.update(value => ({ ...value, resultMail: { ...value.resultMail, ...change } }));
  }

  addressTyped(text: string): void {
    this.address.set(text);
    this.addressProblem.set('');
    // Choosing a suggestion fills in the whole address at once.
    if (this.suggestions().some(person => person.email === text)) this.addAddress();
  }

  addressKey(event: KeyboardEvent): void {
    if (event.key !== 'Enter' && event.key !== ',' && event.key !== ';') return;
    event.preventDefault();
    this.addAddress();
  }

  /** Takes one address or a pasted list of them. */
  addAddress(): void {
    const typed = this.address().split(/[\s,;]+/).map(part => part.trim().toLowerCase()).filter(Boolean);
    if (typed.length === 0) return;
    const wrong = typed.filter(part => !EMAIL.test(part));
    const recipients = [...new Set([...this.value().resultMail.recipients, ...typed.filter(part => EMAIL.test(part))])];
    if (recipients.length > MAX_RECIPIENTS) {
      this.addressProblem.set(`A result can be sent to ${MAX_RECIPIENTS} addresses at most.`);
      return;
    }
    this.setMail({ recipients });
    this.address.set(wrong.join(', '));
    this.addressProblem.set(wrong.length ? `Not a valid email address: ${wrong.join(', ')}` : '');
  }

  removeAddress(email: string): void {
    this.setMail({ recipients: this.value().resultMail.recipients.filter(other => other !== email) });
  }

  addMyself(): void {
    this.address.set(this.auth.user()?.email || '');
    this.addAddress();
  }

  nameFor(email: string): string {
    return this.people().find(person => person.email.toLowerCase() === email)?.name || email;
  }
}
