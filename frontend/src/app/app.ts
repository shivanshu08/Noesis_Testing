import { Component, effect, inject, signal } from '@angular/core';
import { RouterOutlet } from '@angular/router';
import { SessionService } from './services/session.service';
import { AlertOverlayComponent } from './components/alert-overlay/alert-overlay';
import { SessionIdle } from './components/session-idle/session-idle';
import { LoadingService } from './services/loading.service';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, AlertOverlayComponent, SessionIdle],
  template: `
    @if (session.ended()) { <app-session-idle /> }
    <app-alert-overlay toastPosition="top-right" />
    <div [attr.aria-busy]="showLoader()" [inert]="session.ended()">
      @if (!session.pageHeld()) { <router-outlet /> }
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
  readonly session = inject(SessionService);
  private readonly loading = inject(LoadingService);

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
}
