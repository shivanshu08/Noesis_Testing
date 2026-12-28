import { Routes } from '@angular/router';
import { authGuard, guestGuard, adminGuard, editGuard, platformGuard } from './guards/auth.guard';

export const routes: Routes = [
  {
    path: '',
    pathMatch: 'full',
    loadComponent: () => import('./pages/platform-launcher/platform-launcher').then(m => m.PlatformLauncher),
  },
  {
    path: 'my-apps',
    canActivate: [authGuard],
    loadComponent: () => import('./pages/platform-launcher/platform-launcher').then(m => m.PlatformLauncher),
  },
  {
    path: 'login',
    canActivate: [guestGuard],
    loadComponent: () => import('./pages/login/login').then(m => m.Login),
  },
  { path: 'account-setup', loadComponent: () => import('./pages/account-setup/account-setup').then(m => m.AccountSetup) },
  {
    path: 'login/:platform',
    canActivate: [guestGuard],
    loadComponent: () => import('./pages/login/login').then(m => m.Login),
  },
  {
    path: '',
    canActivate: [authGuard],
    loadComponent: () => import('./layout/main-layout/main-layout').then(m => m.MainLayout),
    children: [
      { path: 'product/:platform', canActivate: [platformGuard], loadComponent: () => import('./pages/product-home/product-home').then(m => m.ProductHome) },
      { path: 'dashboard', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/dashboard/dashboard').then(m => m.Dashboard) },
      { path: 'scripts', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/scripts/scripts').then(m => m.Scripts) },
      { path: 'scripts/:id/configuration/attachments', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/script-attachments/script-attachments').then(m => m.ScriptAttachments) },
      { path: 'scripts/:id/configuration', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/script-configuration/script-configuration').then(m => m.ScriptConfiguration) },
      { path: 'runner', canActivate: [platformGuard, editGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/runner/runner').then(m => m.Runner) },
      { path: 'running-now', canActivate: [platformGuard, editGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/running-now/running-now').then(m => m.RunningNow) },
      { path: 'parallel', canActivate: [platformGuard, editGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/parallel/parallel').then(m => m.Parallel) },
      { path: 'suites', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/suites/suites').then(m => m.Suites) },
      { path: 'history', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/history/history').then(m => m.History) },
      { path: 'run/:id', canActivate: [platformGuard], data: {platform: 'test-automation'}, loadComponent: () => import('./pages/run-detail/run-detail').then(m => m.RunDetail) },
      { path: 'users', canActivate: [adminGuard], loadComponent: () => import('./pages/login/users').then(m => m.Users) },
      { path: 'gateway-admin', canActivate: [adminGuard], loadComponent: () => import('./pages/gateway-admin/gateway-admin').then(m => m.GatewayAdmin) },
      { path: 'notifications', loadComponent: () => import('./pages/notifications/notifications').then(m => m.Notifications) },
      { path: '', redirectTo: 'dashboard', pathMatch: 'full' },
    ],
  },
  { path: '**', redirectTo: '' },
];
