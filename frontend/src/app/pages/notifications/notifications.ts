import { Component, OnInit, signal, computed, effect } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { TableModule } from 'primeng/table';
import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { InputTextModule } from 'primeng/inputtext';
import { SelectModule } from 'primeng/select';
import { TagModule } from 'primeng/tag';
import { TooltipModule } from 'primeng/tooltip';
import { IconFieldModule } from 'primeng/iconfield';
import { InputIconModule } from 'primeng/inputicon';
import { MessageService } from 'primeng/api';
import { AlertOverlayService } from '../../services/alert-overlay.service';

import { NotificationService, AppNotification } from '../../services/notification.service';

@Component({
  selector: 'app-notifications',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    TableModule,
    CardModule,
    ButtonModule,
    InputTextModule,
    SelectModule,
    TagModule,
    TooltipModule,
    IconFieldModule,
    InputIconModule,
  ],
  templateUrl: './notifications.html',
  styleUrl: './notifications.scss',
})
export class Notifications implements OnInit {
  // Signals
  filteredNotifications = signal<AppNotification[]>([]);
  selectedNotifications = signal<AppNotification[]>([]);
  expandedRows: { [key: string]: boolean } = {};

  // Filter signals
  searchTerm = signal('');
  selectedSeverity = signal<string | undefined>(undefined);
  selectedSource = signal<string | undefined>(undefined);
  selectedCategory = signal<string | undefined>(undefined);
  selectedReadStatus = signal<'all' | 'read' | 'unread'>('all');
  // Date inputs give text such as 2026-12-29, or an empty value.
  dateFromFilter = signal('');
  dateToFilter = signal('');

  // Pagination
  rows = signal(10);

  unreadCount = computed(() => this.notificationService.notifications().filter(n => !n.read).length);

  hasActiveFilters = computed(() =>
    !!(this.searchTerm() || this.selectedSeverity() || this.selectedSource() || this.selectedCategory()
      || this.selectedReadStatus() !== 'all' || this.dateFromFilter() || this.dateToFilter())
  );

  // Severity counts for the summary cards
  severityCounts = computed(() => {
    const all = this.notificationService.notifications();
    return {
      error: all.filter(n => n.severity === 'error').length,
      warn: all.filter(n => n.severity === 'warn').length,
      info: all.filter(n => n.severity === 'info').length,
      success: all.filter(n => n.severity === 'success').length,
    };
  });

  // Available filter options
  severityOptions = [
    { label: 'All Severities', value: undefined },
    { label: 'Success', value: 'success' },
    { label: 'Error', value: 'error' },
    { label: 'Warning', value: 'warn' },
    { label: 'Info', value: 'info' },
  ];

  readStatusOptions = [
    { label: 'All Statuses', value: 'all' },
    { label: 'Unread', value: 'unread' },
    { label: 'Read', value: 'read' },
  ];

  sourceOptions = computed(() => [
    { label: 'All Sources', value: undefined },
    ...this.notificationService.getUniqueSources().map(s => ({
      label: s,
      value: s,
    })),
  ]);

  categoryOptions = computed(() => [
    { label: 'All Categories', value: undefined },
    ...this.notificationService.getUniqueCategories().map(c => ({
      label: c,
      value: c,
    })),
  ]);

  constructor(
    public notificationService: NotificationService,
    private alertOverlay: AlertOverlayService,
    private messageService: MessageService,
    private router: Router
  ) {
    // The list arrives after the page opens and refreshes in the background.
    effect(() => this.applyFilters());
  }

  ngOnInit() {
    this.notificationService.load(30);
  }

  reload() {
    this.notificationService.load(30, true);
  }

  showAll() {
    this.selectedSeverity.set(undefined);
    this.selectedReadStatus.set('all');
    this.applyFilters();
  }

  toggleUnread() {
    this.selectedReadStatus.set(this.selectedReadStatus() === 'unread' ? 'all' : 'unread');
    this.applyFilters();
  }

  quickFilterSeverity(severity: string | undefined) {
    if (this.selectedSeverity() === severity) {
      this.selectedSeverity.set(undefined);
    } else {
      this.selectedSeverity.set(severity);
    }
    this.applyFilters();
  }

  applyFilters() {
    const filters = {
      severity: this.selectedSeverity(),
      source: this.selectedSource(),
      category: this.selectedCategory(),
      readStatus: this.selectedReadStatus(),
      searchTerm: this.searchTerm(),
      dateRange: this.dateFromFilter() || this.dateToFilter()
        ? {
            start: new Date(`${this.dateFromFilter() || '1970-01-01'}T00:00:00`),
            end: this.dateToFilter() ? new Date(`${this.dateToFilter()}T23:59:59.999`) : new Date(),
          }
        : undefined,
    };

    const filtered = this.notificationService.filterNotifications(
      this.notificationService.notifications(),
      filters
    );

    filtered.sort((a, b) => new Date(b.time).getTime() - new Date(a.time).getTime());
    this.filteredNotifications.set(filtered);
  }

  onFilterChange() {
    this.applyFilters();
  }

  clearFilters() {
    this.searchTerm.set('');
    this.selectedSeverity.set(undefined);
    this.selectedSource.set(undefined);
    this.selectedCategory.set(undefined);
    this.selectedReadStatus.set('all');
    this.dateFromFilter.set('');
    this.dateToFilter.set('');
    this.applyFilters();
    this.messageService.add({ severity: 'info', summary: 'Filters Cleared', life: 2000 });
  }

  severityLabel(severity: AppNotification['severity']): string {
    return severity === 'warn' ? 'Warning' : severity.charAt(0).toUpperCase() + severity.slice(1);
  }

  severityTag(severity: AppNotification['severity']): 'success' | 'info' | 'warn' | 'danger' {
    return severity === 'error' ? 'danger' : severity;
  }

  toggleExpanded(notifId: string) {
    this.expandedRows[notifId] = !this.expandedRows[notifId];
  }

  async deleteNotification(notification: AppNotification) {
    const confirmed = await this.alertOverlay.confirm({
      message: `Delete notification: "${notification.summary}"?`,
      title: 'Confirm',
      icon: 'pi pi-trash',
      acceptLabel: 'Delete',
      rejectLabel: 'Cancel',
      acceptIcon: 'pi pi-trash',
      rejectIcon: 'pi pi-times',
      danger: true,
    });

    if (!confirmed) return;

    this.notificationService.delete(notification.id);
    this.applyFilters();
    this.messageService.add({
      severity: 'success',
      summary: 'Deleted',
      detail: 'Notification removed',
      life: 2000,
    });
  }

  async deleteSelected() {
    if (this.selectedNotifications().length === 0) {
      this.messageService.add({
        severity: 'warn',
        summary: 'No Selection',
        detail: 'Please select notifications to delete',
        life: 2000,
      });
      return;
    }

    const confirmed = await this.alertOverlay.confirm({
      message: `Delete ${this.selectedNotifications().length} notification(s)?`,
      title: 'Confirm',
      icon: 'pi pi-trash',
      acceptLabel: 'Delete',
      rejectLabel: 'Cancel',
      acceptIcon: 'pi pi-trash',
      rejectIcon: 'pi pi-times',
      danger: true,
    });

    if (!confirmed) return;

    const ids = this.selectedNotifications().map(n => n.id);
    this.notificationService.deleteMultiple(ids).subscribe({
      next: () => {
        this.selectedNotifications().forEach(n => this.notificationService.delete(n.id));
        this.applyFilters();
        this.selectedNotifications.set([]);
        this.messageService.add({
          severity: 'success',
          summary: 'Deleted',
          detail: `${ids.length} notification(s) removed`,
          life: 2000,
        });
      },
      error: () => {
        this.messageService.add({
          severity: 'error',
          summary: 'Error',
          detail: 'Failed to delete notifications',
          life: 2000,
        });
      },
    });
  }

  open(notification: AppNotification) {
    if (!notification.actionUrl) return;
    if (!notification.read) this.notificationService.markAsRead(notification.id).subscribe({ next: () => this.notificationService.load(30, true) });
    this.router.navigateByUrl(notification.actionUrl);
  }

  markAsRead(notification: AppNotification) {
    this.notificationService.markAsRead(notification.id).subscribe({
      next: () => {
        const updated = this.notificationService.notifications().map(n =>
          n.id === notification.id ? { ...n, read: true } : n
        );
        this.notificationService.notifications.set(updated);
        this.applyFilters();
        this.messageService.add({
          severity: 'info',
          summary: 'Marked',
          detail: 'Notification marked as read',
          life: 2000,
        });
      },
    });
  }

  markSelectedAsRead() {
    if (this.selectedNotifications().length === 0) {
      this.messageService.add({
        severity: 'warn',
        summary: 'No Selection',
        detail: 'Please select notifications to mark',
        life: 2000,
      });
      return;
    }

    const ids = this.selectedNotifications().map(n => n.id);
    this.notificationService.markMultipleAsRead(ids).subscribe({
      next: () => {
        const updated = this.notificationService.notifications().map(n =>
          ids.includes(n.id) ? { ...n, read: true } : n
        );
        this.notificationService.notifications.set(updated);
        this.applyFilters();
        this.selectedNotifications.set([]);
        this.messageService.add({
          severity: 'success',
          summary: 'Marked',
          detail: `${ids.length} notification(s) marked as read`,
          life: 2000,
        });
      },
    });
  }

  async clearAllNotifications() {
    const confirmed = await this.alertOverlay.confirm({
      message: 'Clear all notifications? This action cannot be undone.',
      title: 'Confirm',
      icon: 'pi pi-exclamation-triangle',
      acceptLabel: 'Clear',
      rejectLabel: 'Cancel',
      acceptIcon: 'pi pi-trash',
      rejectIcon: 'pi pi-times',
      danger: true,
    });

    if (!confirmed) return;

    this.notificationService.clearAll();
    this.applyFilters();
    this.selectedNotifications.set([]);
    this.messageService.add({
      severity: 'success',
      summary: 'Cleared',
      detail: 'All notifications removed',
      life: 2000,
    });
  }

  exportToCSV() {
    this.notificationService.exportToCSV(this.filteredNotifications());
    this.messageService.add({
      severity: 'success',
      summary: 'Exported',
      detail: 'Notifications exported to CSV',
      life: 2000,
    });
  }

  formatDate(date: Date): string {
    return new Date(date).toLocaleString();
  }

  getReadStatus(read: boolean): string {
    return read ? 'Read' : 'Unread';
  }
}
