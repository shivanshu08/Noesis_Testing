import { Component } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { HttpClient } from '@angular/common/http';
import { environment } from '../../../environments/environment';

@Component({
  selector: 'app-account-setup',
  standalone: true,
  imports: [CommonModule, FormsModule, RouterLink],
  template: `
    <main class="setup-page"><section class="setup-card">
      <img class="setup-mark noesis-logo-image" src="assets/images/noesis-logo.png" alt="NOESIS Manager logo" /><p class="eyebrow">NOESIS MANAGER</p>
      <h1>Set your password</h1><p class="intro">Choose a strong password to secure your account.</p>
      @if (done) { <div class="notice success">{{message}} <a routerLink="/login">Go to sign in</a></div> }
      @else {
        @if (error) { <div class="notice error">{{error}}</div> }
        <form (ngSubmit)="submit()"><label for="password">New password</label><input id="password" type="password" name="password" [(ngModel)]="password" minlength="8" required autocomplete="new-password" placeholder="At least 8 characters">
        <label for="confirm">Confirm password</label><input id="confirm" type="password" name="confirm" [(ngModel)]="confirm" required autocomplete="new-password" placeholder="Enter it again">
        <button type="submit" [disabled]="saving || !token">{{saving ? 'Saving…' : 'Set password'}}</button></form>
      }
    </section></main>`,
  styles: [`:host{display:block;min-height:100vh;background:radial-gradient(ellipse at 50% 10%,#edf3ff,transparent 50%),#f8faff;color:#12203d;font-family:Inter,Arial,sans-serif}.setup-page{min-height:100vh;display:grid;place-items:center;padding:24px}.setup-card{background:white;width:min(440px,100%);padding:38px;border:1px solid #dce5f3;border-radius:18px;box-shadow:0 20px 60px #132b5012}.setup-mark{width:64px;height:64px;object-fit:contain;padding:6px;background:#fff;border:1px solid #dce5f3;border-radius:16px;display:block}.eyebrow{font-size:11px;letter-spacing:.16em;color:#52729b;font-weight:700;margin:25px 0 8px}.setup-card h1{font-size:28px;margin:0}.intro{color:#71829c;margin:8px 0 24px}label{display:block;font-size:13px;font-weight:650;margin:16px 0 7px}input{box-sizing:border-box;width:100%;height:46px;border:1px solid #cad6e6;border-radius:8px;padding:0 12px;font:inherit}input:focus{outline:2px solid #8eb5ff;border-color:#4584f6}button{width:100%;height:46px;margin-top:22px;border:0;border-radius:8px;background:#3478f6;color:white;font-weight:700;font:inherit;cursor:pointer}button:disabled{opacity:.6}.notice{padding:12px;border-radius:8px;font-size:13px}.success{background:#edf9f2;color:#087b49}.error{background:#fff0f0;color:#b42318}.success a{display:block;margin-top:10px;color:inherit;font-weight:700}`]
})
export class AccountSetup {
  token = '';
  password = ''; confirm = ''; saving = false; done = false; error = ''; message = '';
  constructor(private route: ActivatedRoute, private http: HttpClient) {
    this.token = this.route.snapshot.queryParamMap.get('token') || '';
    if (!this.token) this.error = 'This setup link is missing its token. Request a new link from your administrator.';
  }
  submit() {
    this.error = '';
    if (this.password.length < 8) { this.error = 'Use at least 8 characters.'; return; }
    if (this.password !== this.confirm) { this.error = 'Passwords do not match.'; return; }
    this.saving = true;
    this.http.post<any>(`${environment.apiUrl}/auth/complete-setup`, {token:this.token,password:this.password}).subscribe({
      next: r => { this.done = true; this.message = r?.message || 'Password set successfully.'; this.saving = false; },
      error: e => { this.error = e.error?.error || 'This setup link is invalid or expired. Request a new one.'; this.saving = false; }
    });
  }
}
