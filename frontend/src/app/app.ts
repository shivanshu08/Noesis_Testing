import { Component, effect, inject, signal } from '@angular/core';
import { RouterOutlet } from '@angular/router';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { SessionService } from './services/session.service';
import { AlertOverlayComponent } from './components/alert-overlay/alert-overlay';
import { AuthService } from './services/auth.service';
import { MessageService } from 'primeng/api';
import { LoadingService } from './services/loading.service';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, CommonModule, FormsModule, AlertOverlayComponent],
  template: `
    <!-- Session Timeout Re-login Dialog -->
    @if (sessionService.showTimeoutAlert()) {
      <div class="session-timeout-overlay" role="presentation">
        <section
          class="session-timeout-alert"
          id="session-timeout-alert"
          role="alertdialog"
          aria-modal="true"
          aria-labelledby="session-timeout-title"
          aria-describedby="session-timeout-description"
          (keydown.escape)="cancelTimedOutSession()"
        >
          <div class="session-timeout-header">
            <div class="session-timeout-icon">
              <i class="pi pi-clock"></i>
            </div>
            <div>
              <h2 id="session-timeout-title">Session Timed Out</h2>
              <p id="session-timeout-description">Login again to continue where you left off.</p>
            </div>
          </div>

          <form class="session-timeout-form" (ngSubmit)="loginAfterTimeout()">
            <label for="session-timeout-username">Username</label>
            <div class="session-timeout-field readonly">
              <i class="pi pi-user"></i>
              <input
                id="session-timeout-username"
                name="sessionTimeoutUsername"
                type="text"
                [value]="sessionService.timedOutUsername()"
                autocomplete="username"
                readonly
              />
            </div>

            <label for="session-timeout-password">Password</label>
            <div class="session-timeout-field" [class.invalid]="timeoutError()">
              <i class="pi pi-lock"></i>
              <input
                id="session-timeout-password"
                name="sessionTimeoutPassword"
                type="password"
                [(ngModel)]="timeoutPassword"
                autocomplete="current-password"
                placeholder="Enter password"
                autofocus
              />
            </div>

            <div class="session-timeout-actions">
              <button type="button" class="session-timeout-cancel" (click)="cancelTimedOutSession()" [disabled]="timeoutLoading()">
                Cancel
              </button>
              <button type="submit" class="session-timeout-login" [disabled]="timeoutLoading()">
                <span>{{ timeoutLoading() ? 'Logging in...' : 'Login' }}</span>
                <i class="pi pi-sign-in"></i>
              </button>
            </div>
          </form>
        </section>
      </div>
    }
    <app-alert-overlay toastPosition="top-right" />
    <div [attr.aria-busy]="showLoader()">
      <router-outlet />
    </div>
    @if (showLoader()) {
      <div class="noesis-loading-overlay">
        <div class="noesis-loading-card" role="status">
          <span class="noesis-loading-spinner" aria-hidden="true"></span>
          <span>Loading…</span>
        </div>
      </div>
    }
  `,
  styles: [],
})
export class App {
  readonly sessionService = inject(SessionService);
  private readonly auth = inject(AuthService);
  private readonly messages = inject(MessageService);
  private readonly loading = inject(LoadingService);

  timeoutPassword = '';
  readonly timeoutLoading = signal(false);
  readonly timeoutError = signal('');
  readonly showLoader = signal(false);

  constructor() {
    effect(onCleanup => {
      if (!this.loading.busy()) {
        this.showLoader.set(false);
        return;
      }
      const delay = setTimeout(() => this.showLoader.set(true), 160);
      onCleanup(() => clearTimeout(delay));
    });
  }

  loginAfterTimeout(): void {
    const username = this.sessionService.timedOutUsername();
    const password = this.timeoutPassword.trim();

    if (!username || !password) {
      this.timeoutError.set('Please enter your password to continue.');
      this.messages.add({ severity: 'warn', summary: 'Password required', detail: this.timeoutError() });
      return;
    }

    this.timeoutLoading.set(true);
    this.timeoutError.set('');

    this.auth.login({ username, password }).subscribe({
      next: () => {
        this.timeoutLoading.set(false);
        this.timeoutPassword = '';
      },
      error: err => {
        this.timeoutLoading.set(false);
        this.timeoutError.set(err.error?.error || 'Login failed. Please check your password.');
        this.messages.add({ severity: 'error', summary: 'Sign-in failed', detail: this.timeoutError() });
      },
    });
  }

  cancelTimedOutSession(): void {
    this.timeoutPassword = '';
    this.timeoutError.set('');
    this.timeoutLoading.set(false);
    this.auth.cancelTimedOutSession();
  }
}

