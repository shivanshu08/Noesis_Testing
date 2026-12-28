import { Injectable, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, tap } from 'rxjs';
import { environment } from '../../environments/environment';
import { PlatformId } from '../models/interfaces';

export interface GatewayPlatform {
  id: PlatformId; name: string; description: string; status: 'operational'|'degraded'|'maintenance'|'unavailable';
  maintenanceMessage?: string; expectedRestoreAt?: string; platformRole?: string; environments?: string[]; expiresAt?: string;
}
export interface GatewayAnnouncement { id:number; title:string; message:string; severity:string; platformId?:PlatformId; }
export interface GatewayPreferences { favorites:PlatformId[]; activeEnvironment:string; recentPlatform?:PlatformId; }
export interface GatewayData { platforms:GatewayPlatform[]; announcements:GatewayAnnouncement[]; preferences?:GatewayPreferences; requests?:any[]; sso?:any; mfaAvailable?:boolean; }

@Injectable({providedIn:'root'})
export class GatewayService {
  private readonly url = `${environment.apiUrl}/gateway`;
  readonly data = signal<GatewayData | null>(null);
  constructor(private http:HttpClient) {}
  load(authenticated: boolean): Observable<GatewayData> {
    if (!authenticated) this.data.set(null);
    return this.http.get<GatewayData>(authenticated ? this.url : `${this.url}/public`).pipe(
      tap(data => this.data.set(data)),
    );
  }
  switchContext(platform: PlatformId, environment: string) {
    return this.http.post<{token: string; platform: PlatformId; environment: string; role: string}>(`${this.url}/switch`, {platform, environment}).pipe(
      tap(result => this.data.update(data => data && ({
        ...data,
        preferences: {
          favorites: data.preferences?.favorites ?? [],
          activeEnvironment: result.environment,
          recentPlatform: result.platform,
        },
      }))),
    );
  }
  savePreferences(preferences: GatewayPreferences) {
    return this.http.put(`${this.url}/preferences`, preferences).pipe(
      tap(() => this.data.update(data => data && ({...data, preferences}))),
    );
  }
  requestAccess(payload:any){ return this.http.post(`${this.url}/access-requests`,payload); }
  admin(){ return this.http.get<any>(`${this.url}/admin`); }
  reviewRequest(id:number,payload:any){ return this.http.put(`${this.url}/access-requests/${id}`,payload); }
  updatePlatform(payload:any){ return this.http.put(`${this.url}/platforms`,payload); }
  announce(payload:any){ return this.http.post(`${this.url}/announcements`,payload); }
  saveTemplate(payload:any){ return this.http.post(`${this.url}/templates`,payload); }
}
