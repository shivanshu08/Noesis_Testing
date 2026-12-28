import { Component, computed, DestroyRef, inject, OnInit, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { MessageService } from 'primeng/api';
import { DialogModule } from 'primeng/dialog';
import { finalize } from 'rxjs';
import { PlatformId } from '../../models/interfaces';
import { AuthService } from '../../services/auth.service';
import { GatewayService } from '../../services/gateway.service';

interface Workspace {
  id: PlatformId;
  name: string;
  description: string;
  icon: string;
  accent: string;
  destination: string;
}

@Component({
  selector: 'app-platform-launcher',
  imports: [FormsModule, RouterLink, DialogModule],
  templateUrl: './platform-launcher.html',
  styleUrl: './platform-launcher.scss',
})
export class PlatformLauncher implements OnInit {
  readonly auth = inject(AuthService);
  readonly gateway = inject(GatewayService);
  private readonly router = inject(Router);
  private readonly messages = inject(MessageService);
  private readonly destroyRef = inject(DestroyRef);
  readonly year = new Date().getFullYear();

  readonly platforms: Workspace[] = [
    { id: 'test-automation', name: 'Test Automation', description: 'Run, monitor, and manage Playwright scenarios and suites.', icon: 'pi-th-large', accent: 'blue', destination: '/dashboard' },
    { id: 'csd-studio', name: 'CSD Studio', description: 'Generate and manage consistent, compliant CSD deliverables.', icon: 'pi-file-edit', accent: 'violet', destination: '/product/csd-studio' },
    { id: 'tenant-provisioning', name: 'Tenant Provisioning', description: 'Create, configure, and track customer tenant environments.', icon: 'pi-cog', accent: 'teal', destination: '/product/tenant-provisioning' },
  ];
  readonly searchQuery = signal('');
  readonly showAccessRequest = signal(false);
  readonly requestSaving = signal(false);
  readonly switching = signal(false);
  readonly updatingFavorite = signal(false);
  readonly appsReady = signal(!this.auth.isLoggedIn());
  readonly appsLoadFailed = signal(false);
  requestForm = { platformId: '', requestedRole: 'viewer', environments: ['uat'], justification: '', temporaryUntil: '' };

  private readonly assignedPlatforms = computed(() => {
    if (!this.auth.isLoggedIn()) return this.platforms;
    if (!this.appsReady() || this.appsLoadFailed()) return [];
    const ids = this.gateway.data()?.preferences
      ? this.gateway.data()!.platforms.map(platform => platform.id)
      : this.auth.user()?.platformAccess ?? ['test-automation'];
    return this.platforms.filter(platform => ids.includes(platform.id));
  });

  readonly visiblePlatforms = computed(() => {
    const query = this.searchQuery().trim().toLowerCase();
    const preferences = this.gateway.data()?.preferences;
    const score = (id: PlatformId) => Number(preferences?.favorites.includes(id)) * 2 + Number(preferences?.recentPlatform === id);
    return this.assignedPlatforms()
      .filter(platform => (platform.name + ' ' + platform.description).toLowerCase().includes(query))
      .sort((a, b) => score(b.id) - score(a.id));
  });

  readonly requestablePlatforms = computed(() => this.platforms.filter(platform =>
    !this.assignedPlatforms().some(assigned => assigned.id === platform.id)));

  ngOnInit(): void {
    this.gateway.load(this.auth.isLoggedIn()).pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: data => {
        if (this.auth.isLoggedIn() && data.preferences) this.auth.updateApplicationAccess(data.platforms.map(platform => platform.id));
        this.appsReady.set(true);
      },
      error: error => {
        this.appsLoadFailed.set(true);
        this.appsReady.set(true);
        this.messages.add({severity: 'error', summary: 'Unable to load applications', detail: error.error?.error});
      },
    });
  }

  platformState(id: PlatformId) {
    return this.gateway.data()?.platforms.find(platform => platform.id === id);
  }

  isFavorite(id: PlatformId): boolean {
    return this.gateway.data()?.preferences?.favorites.includes(id) ?? false;
  }

  toggleFavorite(id: PlatformId): void {
    const preferences = this.gateway.data()?.preferences;
    if (!preferences || this.updatingFavorite() || this.switching()) return;
    const favorites = this.isFavorite(id) ? preferences.favorites.filter(favorite => favorite !== id) : [...preferences.favorites, id];
    this.updatingFavorite.set(true);
    this.gateway.savePreferences({...preferences, favorites}).pipe(
      finalize(() => this.updatingFavorite.set(false)), takeUntilDestroyed(this.destroyRef),
    ).subscribe({
      error: error => this.messages.add({severity: 'error', summary: 'Unable to update favorites', detail: error.error?.error}),
    });
  }

  launch(platform: Workspace): void {
    const status = this.platformState(platform.id)?.status;
    if (status === 'maintenance' || status === 'unavailable' || this.switching() || this.updatingFavorite()) return;
    if (!this.auth.isLoggedIn()) {
      void this.router.navigate(['/login', platform.id]);
      return;
    }
    this.switching.set(true);
    const preferred = this.gateway.data()?.preferences?.activeEnvironment ?? 'uat';
    const environments = this.platformState(platform.id)?.environments;
    const environment = environments?.length && !environments.includes(preferred) ? environments[0] : preferred;
    this.gateway.switchContext(platform.id, environment).pipe(
      finalize(() => this.switching.set(false)), takeUntilDestroyed(this.destroyRef),
    ).subscribe({
      next: response => {
        this.auth.applyContextToken(response.token, response.role);
        void this.router.navigate([platform.destination]);
      },
      error: error => this.messages.add({severity: 'error', summary: 'Unable to open application', detail: error.error?.error}),
    });
  }

  openRequest(): void {
    const platform = this.requestablePlatforms()[0];
    if (!platform) return;
    this.requestForm = {platformId: platform.id, requestedRole: 'viewer', environments: ['uat'], justification: '', temporaryUntil: ''};
    this.showAccessRequest.set(true);
  }

  submitRequest(): void {
    if (this.requestSaving()) return;
    if (!this.requestForm.platformId || this.requestForm.justification.trim().length < 10) {
      this.messages.add({severity: 'warn', summary: 'Business justification required', detail: 'Enter at least 10 characters describing why you need access.'});
      return;
    }
    this.requestSaving.set(true);
    this.gateway.requestAccess(this.requestForm).pipe(
      finalize(() => this.requestSaving.set(false)), takeUntilDestroyed(this.destroyRef),
    ).subscribe({
      next: () => {
        this.showAccessRequest.set(false);
        this.messages.add({severity: 'success', summary: 'Access request submitted', detail: 'An administrator will review your request.'});
      },
      error: error => this.messages.add({severity: 'error', summary: 'Unable to submit request', detail: error.error?.error}),
    });
  }
}
