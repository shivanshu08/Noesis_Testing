import { Component, OnInit, signal, computed } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { TableModule } from 'primeng/table';
import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { DialogModule } from 'primeng/dialog';
import { InputTextModule } from 'primeng/inputtext';
import { PasswordModule } from 'primeng/password';
import { SelectModule } from 'primeng/select';
import { TagModule } from 'primeng/tag';
import { CheckboxModule } from 'primeng/checkbox';
import { AvatarModule } from 'primeng/avatar';
import { InputGroupModule } from 'primeng/inputgroup';
import { InputGroupAddonModule } from 'primeng/inputgroupaddon';
import { MessageService } from 'primeng/api';
import { FileUploadModule } from 'primeng/fileupload';
import { TooltipModule } from 'primeng/tooltip';
import { AlertOverlayService } from '../../services/alert-overlay.service';
import { AuthService } from '../../services/auth.service';
import { environment } from '../../../environments/environment';
import { PlatformId } from '../../models/interfaces';
import { finalize } from 'rxjs';

@Component({
  selector: 'app-users',
  standalone: true,
  imports: [CommonModule, FormsModule, TableModule, CardModule, ButtonModule, DialogModule, InputTextModule, PasswordModule, SelectModule, TagModule, CheckboxModule, AvatarModule, InputGroupModule, InputGroupAddonModule, FileUploadModule, TooltipModule],
  templateUrl: './users.html',
  styleUrls: ['./users.scss']
})
export class Users implements OnInit {
  private readonly apiUrl = `${environment.apiUrl}/users`;
  users = signal<any[]>([]);
  loading = signal(true);
  saving = signal(false);
  userDialog = false;
  userForm: any = {};
  isEdit = false;

  // New Statistics Signals
  totalRuns = signal(0);
  totalSuites = signal(0);
  totalScripts = signal(0);
  activeCount = signal(0);
  lockedCount = signal(0);
  search = signal('');
  appFilter = signal('all');
  roleFilter = signal('all');
  activityFilter = signal('all');
  historyDialog = false;
  historyUser = '';
  history = signal<any[]>([]);
  historyLoading = signal(false);
  filteredUsers = computed(() => {
    const term=this.search().trim().toLowerCase(), app=this.appFilter(), role=this.roleFilter(), activity=this.activityFilter();
    return this.users().filter(u => (!term || [u.username,u.full_name,u.email].some(v=>String(v||'').toLowerCase().includes(term)))
      && (app==='all' || (u.platformAccess||[]).includes(app))
      && (role==='all' || u.role===role || Object.values(u.applicationRoles||{}).includes(role))
      && (activity==='all' || (activity==='locked' ? u.is_locked : activity==='disabled' ? !u.is_active : activity==='never' ? !u.last_login : activity==='inactive30' ? this.daysSince(u.last_login)>=30 : true)));
  });

  readonly platforms: { id: PlatformId; label: string; icon: string }[] = [
    { id: 'test-automation', label: 'Test Automation', icon: 'pi-bolt' },
    { id: 'csd-studio', label: 'CSD Studio', icon: 'pi-file-edit' },
    { id: 'tenant-provisioning', label: 'Tenant Provisioning', icon: 'pi-building' }
  ];

  roles = [
    { label: 'Admin', value: 'admin' },
    { label: 'Tester', value: 'tester' },
    { label: 'Viewer', value: 'viewer' }
  ];

  constructor(
    private http: HttpClient, 
    private messageService: MessageService, 
    private alertOverlay: AlertOverlayService,
    private authService: AuthService
  ) {}

  ngOnInit() {
    this.loadUsers();
  }

  private getHeaders() {
    return new HttpHeaders().set('Authorization', `Bearer ${this.authService.getToken()}`);
  }

  loadUsers() {
    this.loading.set(true);
    this.http.get<any[]>(this.apiUrl, { headers: this.getHeaders() }).subscribe({
      next: (data) => {
        const users = data.map((user) => ({
          ...user,
          full_name: user.full_name ?? user.fullName,
          is_active: user.is_active ?? user.isActive,
          is_locked: user.is_locked ?? user.isLocked,
          avatar_url: user.avatar_url ?? user.avatarUrl,
          run_count: user.run_count ?? user.runCount ?? 0,
          suites_created: user.suites_created ?? user.suitesCreated ?? 0,
          scripts_registered: user.scripts_registered ?? user.scriptsRegistered ?? 0,
          platformAccess: user.platformAccess ?? user.platform_access ?? [],
          applicationRoles: user.application_roles ?? user.applicationRoles ?? {}
        }));
        this.users.set(users);
        
        // Calculate Statistics
        this.totalRuns.set(users.reduce((acc, user) => acc + (user.run_count || 0), 0));
        this.totalSuites.set(users.reduce((acc, user) => acc + (user.suites_created || 0), 0));
        this.totalScripts.set(users.reduce((acc, user) => acc + (user.scripts_registered || 0), 0));
        this.activeCount.set(users.filter(user => user.is_active).length);
        this.lockedCount.set(users.filter(user => user.is_locked).length);
        
        this.loading.set(false);
      },
      error: (err) => {
        this.messageService.add({ severity: 'error', summary: 'Error', detail: 'Failed to load users.' });
        this.loading.set(false);
      }
    });
  }

  openNew() {
    this.userForm = { role: 'tester', isActive: true, avatarUrl: '', platformAccess: [], applicationRoles: {}, sendInvite: true };
    this.isEdit = false;
    this.userDialog = true;
  }

  editUser(user: any) {
    this.userForm = { ...user, fullName: user.full_name, isActive: user.is_active, avatarUrl: user.avatar_url, platformAccess: [...user.platformAccess], applicationRoles: {...(user.applicationRoles||{})} };
    this.isEdit = true;
    this.userDialog = true;
  }

  onFileSelect(event: any) {
    const file = event.target?.files?.[0] || event.files?.[0];
    if (file) {
      const reader = new FileReader();
      reader.onload = (e: any) => {
        const img = new Image();
        img.onload = () => {
          const canvas = document.createElement('canvas');
          const MAX_SIZE = 150;
          let width = img.width;
          let height = img.height;
          if (width > height) {
            if (width > MAX_SIZE) { height *= MAX_SIZE / width; width = MAX_SIZE; }
          } else {
            if (height > MAX_SIZE) { width *= MAX_SIZE / height; height = MAX_SIZE; }
          }
          canvas.width = width;
          canvas.height = height;
          const ctx = canvas.getContext('2d');
          if (ctx) {
            ctx.drawImage(img, 0, 0, width, height);
            this.userForm = { ...this.userForm, avatarUrl: canvas.toDataURL('image/jpeg', 0.6) };
          } else {
            this.userForm = { ...this.userForm, avatarUrl: e.target.result };
          }
        };
        img.src = e.target.result;
      };
      reader.readAsDataURL(file);
    }
    if (event.target) event.target.value = ''; // Reset native input
    if (event.options && event.options.clear) event.options.clear();
  }

  hasPlatform(id: PlatformId): boolean { return (this.userForm.platformAccess || []).includes(id); }

  togglePlatform(id: PlatformId, enabled: boolean) {
    const current: PlatformId[] = this.userForm.platformAccess || [];
    this.userForm.platformAccess = enabled ? [...new Set([...current, id])] : current.filter(value => value !== id);
    const roles={...(this.userForm.applicationRoles||{})};
    if(enabled && !roles[id]) roles[id]=this.userForm.role||'tester';
    if(!enabled) delete roles[id];
    this.userForm.applicationRoles=roles;
  }

  setApplicationRole(id: PlatformId, role: string) { this.userForm.applicationRoles={...(this.userForm.applicationRoles||{}),[id]:role}; }
  daysSince(date: string | null): number { return date ? Math.floor((Date.now()-new Date(date).getTime())/86400000) : 99999; }
  openHistory(user:any) {
    this.historyUser=user.full_name||user.username; this.historyDialog=true; this.historyLoading.set(true); this.history.set([]);
    this.http.get<any[]>(`${this.apiUrl}/${user.id}/history`,{headers:this.getHeaders()}).pipe(finalize(()=>this.historyLoading.set(false))).subscribe({next:d=>this.history.set(d),error:()=>this.messageService.add({severity:'error',summary:'Error',detail:'Could not load user history.'})});
  }
  sendInvite(user:any) {
    this.http.post(`${this.apiUrl}/${user.id}/invite`,{}, {headers:this.getHeaders()}).subscribe({next:()=>this.messageService.add({severity:'success',summary:'Email sent',detail:`Account setup link sent to ${user.email}.`}),error:e=>this.messageService.add({severity:'error',summary:'Email not sent',detail:e.error?.error||'Could not send account email.'})});
  }

  platformLabel(id: string): string { return this.platforms.find(platform => platform.id === id)?.label || id; }
  saveUser() {
    if (this.saving()) return;
    this.saving.set(true);
    const headers = this.getHeaders();
    const request = this.isEdit 
      ? this.http.put(`${this.apiUrl}/${this.userForm.id}`, this.userForm, { headers })
      : this.http.post(this.apiUrl, this.userForm, { headers });

    request.pipe(finalize(() => this.saving.set(false))).subscribe({
      next: () => {
        this.messageService.add({ severity: 'success', summary: 'Successful', detail: `User ${this.isEdit ? 'Updated' : 'Created'}` });
        this.userDialog = false;
        this.loadUsers();
      },
      error: (err) => this.messageService.add({ severity: 'error', summary: 'Error', detail: err.error?.error || 'Failed to save user' })
    });
  }

  toggleUserLock(user: any) {
    const nextLockedState = !user.is_locked;
    this.http.put(
      `${this.apiUrl}/${user.id}/lock`,
      { isLocked: nextLockedState },
      { headers: this.getHeaders() }
    ).subscribe({
      next: () => {
        this.messageService.add({
          severity: 'success',
          summary: 'Successful',
          detail: `User ${nextLockedState ? 'Locked' : 'Unlocked'}`
        });
        this.loadUsers();
      },
      error: (err) => this.messageService.add({
        severity: 'error',
        summary: 'Error',
        detail: err.error?.error || 'Failed to update user lock status'
      })
    });
  }

  async deleteUser(user: any) {
    const confirmed = await this.alertOverlay.confirm({
      message: 'Are you sure you want to delete ' + user.username + '?',
      title: 'Confirm',
      icon: 'pi pi-trash',
      acceptLabel: 'Delete',
      rejectLabel: 'Cancel',
      acceptIcon: 'pi pi-trash',
      rejectIcon: 'pi pi-times',
      danger: true,
    });

    if (!confirmed) return;

    this.http.delete(`${this.apiUrl}/${user.id}`, { headers: this.getHeaders() }).subscribe({
      next: () => {
        this.messageService.add({ severity: 'success', summary: 'Successful', detail: 'User Deleted' });
        this.loadUsers();
      },
      error: (err) => this.messageService.add({ severity: 'error', summary: 'Error', detail: err.error?.error || 'Failed to delete user' })
    });
  }
}
