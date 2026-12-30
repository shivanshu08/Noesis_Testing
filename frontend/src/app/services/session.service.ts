import { Injectable, computed, signal } from '@angular/core';
import { Observable, Subject, take } from 'rxjs';

/** State of the "Session Idle" window, and the runs that keep a session alive. */
@Injectable({ providedIn: 'root' })
export class SessionService {
  /** The session has ended. The window asks for the password on the page the user is on. */
  readonly ended = signal(false);
  /** The page was opened with an ended session, so its content waits for the sign-in. */
  readonly pageHeld = signal(false);
  private readonly answered = new Subject<boolean>();
  readonly executionTimeoutHoldCount = signal(0);
  readonly isExecutionInProgress = computed(() => this.executionTimeoutHoldCount() > 0);
  readonly executionActivityChanged = new Subject<boolean>();

  private readonly executionTimeoutHolds = new Set<string>();

  /** Emits once: true after signing in again, false after logging out. */
  whenAnswered(): Observable<boolean> {
    return this.answered.pipe(take(1));
  }

  /** Closes the window and tells the waiting requests how to go on. */
  answer(signedIn: boolean): void {
    this.ended.set(false);
    if (signedIn) this.pageHeld.set(false);
    this.answered.next(signedIn);
  }

  holdExecutionTimeout(key: string): void {
    if (!key || this.executionTimeoutHolds.has(key)) return;
    const wasActive = this.executionTimeoutHolds.size > 0;
    this.executionTimeoutHolds.add(key);
    this.executionTimeoutHoldCount.set(this.executionTimeoutHolds.size);
    if (!wasActive) {
      this.executionActivityChanged.next(true);
    }
  }

  releaseExecutionTimeout(key: string): void {
    if (!key || !this.executionTimeoutHolds.delete(key)) return;
    this.executionTimeoutHoldCount.set(this.executionTimeoutHolds.size);
    if (this.executionTimeoutHolds.size === 0) {
      this.executionActivityChanged.next(false);
    }
  }

  clearExecutionTimeoutHolds(): void {
    if (this.executionTimeoutHolds.size === 0) return;
    this.executionTimeoutHolds.clear();
    this.executionTimeoutHoldCount.set(0);
    this.executionActivityChanged.next(false);
  }
}
