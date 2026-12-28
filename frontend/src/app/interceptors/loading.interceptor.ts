import { HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { defer, finalize } from 'rxjs';
import { environment } from '../../environments/environment';
import { isBackgroundRequest, LoadingService } from '../services/loading.service';

export const loadingInterceptor: HttpInterceptorFn = (request, next) => {
  if (!request.url.startsWith(environment.apiUrl + '/') || isBackgroundRequest(request.context)) {
    return next(request);
  }
  const loading = inject(LoadingService);
  return defer(() => {
    const finish = loading.start();
    return next(request).pipe(finalize(finish));
  });
};
