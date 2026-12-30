import { Component, computed, ElementRef, inject, OnDestroy, OnInit, signal, viewChild } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { AuthService } from '../../services/auth.service';
import { ThemeService } from '../../services/theme.service';

const APPLICATIONS = { 'test-automation': 'Test Automation', 'csd-studio': 'CSD Studio', 'tenant-provisioning': 'Tenant Provisioning' };

/** Asks for the password again on the current page after the session has ended. */
@Component({
  selector: 'app-session-idle',
  imports: [FormsModule],
  templateUrl: './session-idle.html',
  styleUrl: './session-idle.scss',
})
export class SessionIdle implements OnInit, OnDestroy {
  readonly auth = inject(AuthService);
  /** After a refresh this window is the only content, so it loads the chosen colours itself. */
  private readonly theme = inject(ThemeService);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly passwordField = viewChild.required<ElementRef<HTMLInputElement>>('passwordField');

  readonly password = signal('');
  readonly code = signal('');
  readonly codeRequired = signal(false);
  readonly passwordVisible = signal(false);
  readonly loading = signal(false);
  readonly error = signal('');
  readonly canSubmit = computed(() => !!this.password() && !this.loading() && (!this.codeRequired() || /^\d{6}$/.test(this.code())));

  get application(): string {
    const platform = this.auth.sessionContext().platform;
    return platform ? APPLICATIONS[platform] ?? platform : 'My Apps';
  }

  ngOnInit(): void {
    window.addEventListener('keydown', this.keepKeys, true);
    window.addEventListener('focusin', this.keepFocus, true);
    setTimeout(() => this.passwordField().nativeElement.focus());
  }

  ngOnDestroy(): void {
    window.removeEventListener('keydown', this.keepKeys, true);
    window.removeEventListener('focusin', this.keepFocus, true);
  }

  submit(): void {
    // One request for each click: the server locks an account after three wrong passwords.
    if (!this.canSubmit()) return;
    this.loading.set(true);
    this.error.set('');
    this.auth.resume(this.password(), this.codeRequired() ? this.code() : undefined).subscribe({
      error: (failure: HttpErrorResponse) => {
        this.loading.set(false);
        if (failure.status === 428) this.codeRequired.set(true);
        else this.error.set(failure.error?.error || 'Could not reach the server. Please try again.');
      },
    });
  }

  /** Dialogs and shortcuts of the page behind must not react, or Escape would close them and lose what was typed. */
  private readonly keepKeys = (event: KeyboardEvent): void => {
    const inside = this.host.nativeElement.contains(event.target as Node);
    if (inside && event.key !== 'Escape') return;
    event.stopImmediatePropagation();
    if (!inside) this.passwordField().nativeElement.focus();
  };

  private readonly keepFocus = (event: FocusEvent): void => {
    if (!this.host.nativeElement.contains(event.target as Node)) this.passwordField().nativeElement.focus();
  };
}
