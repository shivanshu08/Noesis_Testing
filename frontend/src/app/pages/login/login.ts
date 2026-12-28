import { Component, signal, OnInit, OnDestroy, Inject } from '@angular/core';
import { CommonModule, DOCUMENT } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { PlatformId } from '../../models/interfaces';
import { InputTextModule } from 'primeng/inputtext';
import { PasswordModule } from 'primeng/password';
import { ButtonModule } from 'primeng/button';
import { MessageModule } from 'primeng/message';
import { CheckboxModule } from 'primeng/checkbox';
import { IconFieldModule } from 'primeng/iconfield';
import { InputIconModule } from 'primeng/inputicon';
import { InputGroupModule } from 'primeng/inputgroup';
import { InputGroupAddonModule } from 'primeng/inputgroupaddon';
import { CardModule } from 'primeng/card';
import { DividerModule } from 'primeng/divider';
import { FloatLabelModule } from 'primeng/floatlabel';
import { SelectModule } from 'primeng/select';
import { MessageService } from 'primeng/api';
import { AuthService } from '../../services/auth.service';
import { GatewayService } from '../../services/gateway.service';
import { ThemeService } from '../../services/theme.service';

@Component({
  selector: 'app-login',
  standalone: true,
  imports: [
    CommonModule, RouterLink, FormsModule, InputTextModule, PasswordModule, ButtonModule,
    MessageModule, CheckboxModule, IconFieldModule, InputIconModule,
    InputGroupModule, InputGroupAddonModule, CardModule, DividerModule,
    FloatLabelModule, SelectModule
  ],
  templateUrl: './login.html',
  styleUrl: './login.scss',
})
export class Login implements OnInit, OnDestroy {
  username = '';
  password = '';
  showPassword = false;
  mfaCode = '';
  mfaRequired = signal(false);
  loading = signal(false);
  currentYear = new Date().getFullYear();
  platform?: PlatformId;
  platformName = 'My Apps';
  rotatingWords = ['Precision', 'Excellence', 'Compliance', 'You', 'Safety'];
  activeWordIndex = signal(0);
  wordChanging = signal(false);
  private wordTimer: ReturnType<typeof setInterval> | null = null;

  constructor(
    private auth: AuthService,
    private router: Router,
    private route: ActivatedRoute,
    public gateway: GatewayService,
    public themeService: ThemeService,
    private messageService: MessageService,
    @Inject(DOCUMENT) private document: Document
  ) {}

  ngOnInit() {
    const requested = this.route.snapshot.paramMap.get('platform') as PlatformId;
    const names: Record<PlatformId, string> = { 'test-automation': 'Test Automation', 'csd-studio': 'CSD Studio', 'tenant-provisioning': 'Tenant Provisioning' };
    if (names[requested]) { this.platform = requested; this.platformName = names[requested]; }
    this.gateway.load(false).subscribe({ error: () => {} });
    // Force Light Mode strictly for the Login page
    this.document.documentElement.classList.remove('dark-mode', 'p-dark');
    this.wordTimer = setInterval(() => {
      this.wordChanging.set(true);
      setTimeout(() => {
        this.activeWordIndex.update(index => (index + 1) % this.rotatingWords.length);
        this.wordChanging.set(false);
      }, 420);
    }, 2200);
  }

  ngOnDestroy() {
    if (this.wordTimer) {
      clearInterval(this.wordTimer);
      this.wordTimer = null;
    }
    // Restore global dark mode preference when leaving login
    if (this.themeService.isDarkMode()) {
      this.document.documentElement.classList.add('dark-mode', 'p-dark');
    }
  }

  onLogin() {
    if (!this.username || !this.password) {
      this.messageService.add({ severity: 'warn', summary: 'Required', detail: 'Please enter username and password.' });
      return;
    }
    this.loading.set(true);

    this.auth.login({ username: this.username, password: this.password, platform: this.platform, environment: 'uat', mfaCode: this.mfaCode || undefined }).subscribe({
      next: () => {
        this.loading.set(false);
        if (!this.platform) return void this.router.navigate(['/my-apps']);
        return void this.router.navigate(this.platform === 'test-automation' ? ['/dashboard'] : ['/product', this.platform]);
      },
      error: (err) => {
        this.loading.set(false);
        if (err.status === 428) { this.mfaRequired.set(true); this.messageService.add({ severity: 'info', summary: 'Verification Required', detail: 'Enter the 6-digit code from your authenticator app.' }); return; }
        this.messageService.add({ severity: 'error', summary: 'Authentication Failed', detail: err.error?.error || 'Login failed. Please try again.' });
      },
    });
  }
}
