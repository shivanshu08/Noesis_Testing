import { CommonModule } from '@angular/common';
import { Component, inject, OnInit, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MessageService } from 'primeng/api';
import { finalize, Observable } from 'rxjs';
import { GatewayService } from '../../services/gateway.service';

@Component({
  selector: 'app-gateway-admin',
  imports: [CommonModule, FormsModule],
  templateUrl: './gateway-admin.html',
  styleUrl: './gateway-admin.scss',
})
export class GatewayAdmin implements OnInit {
  private readonly gateway = inject(GatewayService);
  private readonly messages = inject(MessageService);
  readonly data = signal<any>(null);
  readonly loading = signal(false);
  announcement = { title: '', message: '', severity: 'info', platformId: '', endsAt: '' };
  template = { name: '', description: '', entitlements: [] };

  ngOnInit(): void {
    this.reload();
  }

  reload(): void {
    if (this.loading()) return;
    this.loading.set(true);
    this.gateway.admin().pipe(finalize(() => this.loading.set(false))).subscribe({
      next: data => this.data.set(data),
      error: error => this.messages.add({severity: 'error', summary: 'Unable to load platform administration', detail: error.error?.error}),
    });
  }

  pendingCount(requests: {status: string}[]): number {
    return (requests || []).filter(request => request.status === 'pending').length;
  }

  updateStatus(platform: any): void {
    this.save(this.gateway.updatePlatform({
      id: platform.id,
      status: platform.status,
      maintenanceMessage: platform.maintenanceMessage,
      expectedRestoreAt: platform.expectedRestoreAt,
    }), 'Application status updated');
  }

  review(request: {id: number}, status: 'approved' | 'rejected'): void {
    this.save(this.gateway.reviewRequest(request.id, {
      status,
      reviewNote: status === 'approved' ? 'Approved by gateway administrator.' : 'Request declined.',
    }), status === 'approved' ? 'Request approved' : 'Request declined');
  }

  publish(): void {
    if (!this.announcement.title.trim() || !this.announcement.message.trim()) {
      this.messages.add({severity: 'warn', summary: 'Enter a title and message'});
      return;
    }
    this.save(this.gateway.announce(this.announcement), 'Announcement published', () => {
      this.announcement = { title: '', message: '', severity: 'info', platformId: '', endsAt: '' };
    });
  }

  saveTemplate(): void {
    if (!this.template.name.trim()) {
      this.messages.add({severity: 'warn', summary: 'Enter a template name'});
      return;
    }
    this.save(this.gateway.saveTemplate(this.template), 'Access template saved', () => {
      this.template = { name: '', description: '', entitlements: [] };
    });
  }

  private save(request: Observable<unknown>, title: string, afterSave?: () => void): void {
    request.subscribe({
      next: () => {
        afterSave?.();
        this.messages.add({severity: 'success', summary: title});
        this.reload();
      },
      error: error => this.messages.add({severity: 'error', summary: 'Unable to save gateway changes', detail: error.error?.error}),
    });
  }
}
