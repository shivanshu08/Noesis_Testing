import { HttpContext, HttpContextToken } from '@angular/common/http';
import { computed, inject, Injectable, signal } from '@angular/core';
import { Router } from '@angular/router';

const BACKGROUND_REQUEST = new HttpContextToken(() => false);

export function backgroundRequest(background = true): HttpContext {
  return new HttpContext().set(BACKGROUND_REQUEST, background);
}

export function isBackgroundRequest(context: HttpContext): boolean {
  return context.get(BACKGROUND_REQUEST);
}

@Injectable({ providedIn: 'root' })
export class LoadingService {
  private readonly router = inject(Router);
  private readonly pending = signal(0);
  readonly busy = computed(() => this.pending() > 0 || this.router.currentNavigation() !== null);

  start(): () => void {
    this.pending.update(count => count + 1);
    return () => this.pending.update(count => count - 1);
  }
}
