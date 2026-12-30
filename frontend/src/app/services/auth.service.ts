import { Injectable, signal, computed, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Router } from '@angular/router';
import { Observable, finalize, tap } from 'rxjs';
import { environment } from '../../environments/environment';
import { User, LoginRequest, LoginResponse, PlatformId } from '../models/interfaces';
import { SessionService } from './session.service';
import { backgroundRequest } from './loading.service';

interface TokenPayload {
  exp: number;
  platform?: PlatformId;
  environment?: string;
}

@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly apiUrl = `${environment.apiUrl}/auth`;
  private readonly tokenKey = 'noesis_token';
  private readonly userKey = 'noesis_user';
  private readonly sessionService = inject(SessionService);
  private readonly sessionRenewalLeadMs = 60000;
  private readonly activeRenewalRetryMs = 20000;
  private sessionExpiryTimer: ReturnType<typeof setTimeout> | null = null;
  private renewingSession = false;
  private lastPayload: TokenPayload | null = null;

  private currentUser = signal<User | null>(this.loadValidUser());
  readonly user = this.currentUser.asReadonly();
  readonly isLoggedIn = computed(() => !!this.currentUser());
  readonly isAdmin = computed(() => this.currentUser()?.role === 'admin');
  readonly isAccountAdmin = computed(() => {
    const user = this.currentUser();
    return (user?.accountRole ?? user?.role) === 'admin';
  });
  readonly isViewer = computed(() => this.currentUser()?.role === 'viewer');
  readonly isTester = computed(() => this.currentUser()?.role === 'tester');
  readonly canEdit = computed(() => {
    const role = this.currentUser()?.role;
    return role === 'admin' || role === 'tester';
  });
  readonly canRun = computed(() => this.canEdit());
  readonly assignedScriptCount = computed(() => this.currentUser()?.assignedScriptCount ?? null);

  constructor(private http: HttpClient, private router: Router) {
    if (this.currentUser() && !this.hasValidToken()) {
      this.sessionService.pageHeld.set(true);
      this.sessionService.ended.set(true);
    }
    this.scheduleSessionExpiry();
    this.sessionService.executionActivityChanged.subscribe(() => this.scheduleSessionExpiry());
    window.addEventListener('storage', event => {
      if (event.key === this.tokenKey || event.key === null) this.sessionChangedInAnotherTab();
    });
  }

  login(credentials: LoginRequest): Observable<LoginResponse> {
    return this.http.post<LoginResponse>(`${this.apiUrl}/login`, credentials).pipe(
      tap(response => {
        // The user first: other tabs read both when the token changes.
        localStorage.setItem(this.userKey, JSON.stringify(response.user));
        localStorage.setItem(this.tokenKey, response.token);
        this.currentUser.set(response.user);
        this.sessionService.answer(true);
        this.scheduleSessionExpiry();
      })
    );
  }

  /** Signs in again in the same application, so that the role and the page stay the same. */
  resume(password: string, mfaCode?: string): Observable<LoginResponse> {
    const { platform, environment } = this.sessionContext();
    return this.login({ username: this.currentUser()?.username ?? '', password, platform, environment, mfaCode });
  }

  /** The application and environment of the current or ended session. */
  sessionContext(): { platform?: PlatformId; environment?: string } {
    const payload = this.readToken(localStorage.getItem(this.tokenKey)) ?? this.lastPayload;
    return { platform: payload?.platform || undefined, environment: payload?.environment || undefined };
  }

  applyContextToken(token: string, role: string): void {
    const user = this.currentUser();
    if (user) {
      const updated = {...user, role, accountRole: user.accountRole ?? user.role};
      this.currentUser.set(updated);
      localStorage.setItem(this.userKey, JSON.stringify(updated));
    }
    localStorage.setItem(this.tokenKey, token);
    this.scheduleSessionExpiry();
  }

  updateApplicationAccess(platformAccess: PlatformId[]): void {
    const user = this.currentUser();
    if (!user) return;
    const updated = {...user, platformAccess};
    this.currentUser.set(updated);
    localStorage.setItem(this.userKey, JSON.stringify(updated));
  }

  logout(): void {
    this.clearLocalSession();
    this.sessionService.answer(false);
    this.sessionService.clearExecutionTimeoutHolds();
    void this.router.navigate(['/']).finally(() => this.sessionService.pageHeld.set(false));
  }

  renewSession(): Observable<{ token: string }> {
    return this.http.post<{ token: string }>(`${this.apiUrl}/renew`, {}, { context: backgroundRequest() }).pipe(
      tap(response => {
        localStorage.setItem(this.tokenKey, response.token);
        this.scheduleSessionExpiry();
      })
    );
  }

  private clearLocalSession(): void {
    this.clearSessionExpiryTimer();
    localStorage.removeItem(this.tokenKey);
    localStorage.removeItem(this.userKey);
    this.currentUser.set(null);
  }

  /**
   * Opens the sign-in window on the current page. The ended token stays stored, so that a refresh returns to the same page.
   * Another tab may have renewed the session in the meantime. Then there is nothing to do, unless the server refused that token.
   */
  sessionExpired(refusedToken?: string | null): void {
    const token = localStorage.getItem(this.tokenKey);
    if (!this.currentUser() || this.sessionService.ended()) return;
    if (this.hasValidToken() && token !== refusedToken) {
      this.scheduleSessionExpiry();
      return;
    }
    this.clearSessionExpiryTimer();
    this.sessionService.ended.set(true);
  }

  /** The token for a request, or null when the session has ended. */
  getToken(): string | null {
    return this.hasValidToken() && !this.sessionService.ended() ? localStorage.getItem(this.tokenKey) : null;
  }

  setupMfa(): Observable<{secret:string;otpauthUri:string}> { return this.http.post<{secret:string;otpauthUri:string}>(`${this.apiUrl}/mfa/setup`, {}); }
  enableMfa(code:string): Observable<any> { return this.http.post(`${this.apiUrl}/mfa/enable`, {code}); }
  disableMfa(password:string): Observable<any> { return this.http.post(`${this.apiUrl}/mfa/disable`, {password}); }
  changePassword(currentPassword: string, newPassword: string): Observable<any> {
    return this.http.put(`${this.apiUrl}/change-password`, { currentPassword, newPassword });
  }

  forgotPassword(email: string): Observable<any> {
    return this.http.post(`${this.apiUrl}/forgot-password`, { email });
  }

  fetchProfile(): Observable<User> {
    return this.http.get<User>(`${this.apiUrl}/me`).pipe(
      tap(user => {
        this.currentUser.set(user);
        localStorage.setItem(this.userKey, JSON.stringify(user));
      })
    );
  }

  /** The signed-in user. After the session has ended the user stays known, except on pages that need no sign-in. */
  private loadValidUser(): User | null {
    const token = localStorage.getItem(this.tokenKey);
    const user = this.storedUser();
    const publicPage = /^\/($|login|account-setup)/.test(window.location.pathname);
    if (user && this.readToken(token) && (this.hasValidToken() || !publicPage)) return user;
    localStorage.removeItem(this.tokenKey);
    localStorage.removeItem(this.userKey);
    return null;
  }

  private storedUser(): User | null {
    try {
      const user = JSON.parse(localStorage.getItem(this.userKey) || 'null') as User | null;
      return user?.username ? user : null;
    } catch {
      return null;
    }
  }

  private sessionChangedInAnotherTab(): void {
    const user = this.currentUser();
    if (!user) return;
    if (!this.hasValidToken()) {
      this.sessionExpired();
      return;
    }
    const stored = this.storedUser();
    if (stored?.id !== user.id) return;
    this.currentUser.set(stored);
    if (this.sessionService.ended()) this.sessionService.answer(true);
    this.scheduleSessionExpiry();
  }

  private scheduleSessionExpiry(): void {
    this.clearSessionExpiryTimer();
    const token = localStorage.getItem(this.tokenKey);
    this.lastPayload = this.readToken(token) ?? this.lastPayload;
    const expiresAt = token ? this.getTokenExpiryMs(token) : null;
    if (!expiresAt || !this.currentUser() || this.sessionService.ended()) return;

    const delay = expiresAt - Date.now();
    if (delay <= 0) {
      this.sessionExpired();
      return;
    }

    // A session is renewed shortly before its end while a run is active.
    if (this.sessionService.isExecutionInProgress()) {
      this.sessionExpiryTimer = setTimeout(() => this.renewActiveExecutionSession(), Math.max(1000, delay - this.sessionRenewalLeadMs));
      return;
    }

    this.sessionExpiryTimer = setTimeout(() => this.sessionExpired(), delay);
  }

  private renewActiveExecutionSession(): void {
    if (!this.sessionService.isExecutionInProgress() || !this.hasValidToken()) {
      this.scheduleSessionExpiry();
      return;
    }
    if (this.renewingSession) return;

    this.renewingSession = true;
    this.renewSession().pipe(finalize(() => this.renewingSession = false)).subscribe({
      error: () => {
        if (this.sessionService.ended()) return;
        const remaining = Math.max(0, (this.getTokenExpiryMs(localStorage.getItem(this.tokenKey) ?? '') ?? 0) - Date.now());
        this.clearSessionExpiryTimer();
        this.sessionExpiryTimer = setTimeout(() => this.renewActiveExecutionSession(), Math.min(this.activeRenewalRetryMs, remaining));
      },
    });
  }

  private clearSessionExpiryTimer(): void {
    if (this.sessionExpiryTimer) {
      clearTimeout(this.sessionExpiryTimer);
      this.sessionExpiryTimer = null;
    }
  }

  private hasValidToken(): boolean {
    const token = localStorage.getItem(this.tokenKey);
    return !!token && (this.getTokenExpiryMs(token) ?? 0) > Date.now();
  }

  private getTokenExpiryMs(token: string): number | null {
    const exp = Number(this.readToken(token)?.exp);
    return Number.isFinite(exp) ? exp * 1000 : null;
  }

  private readToken(token: string | null): TokenPayload | null {
    try {
      return JSON.parse(atob(token!.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')));
    } catch {
      return null;
    }
  }
}
