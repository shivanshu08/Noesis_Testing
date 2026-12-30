import { HttpErrorResponse, HttpEvent, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { catchError, EMPTY, Observable, switchMap, throwError } from 'rxjs';
import { environment } from '../../environments/environment';
import { AuthService } from '../services/auth.service';
import { isBackgroundRequest } from '../services/loading.service';
import { SessionService } from '../services/session.service';

export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const auth = inject(AuthService);
  const session = inject(SessionService);
  if (!req.url.startsWith(environment.apiUrl + '/') || req.url.endsWith('/auth/login') || !auth.isLoggedIn()) return next(req);

  const send = (retried: boolean): Observable<HttpEvent<unknown>> => {
    const token = auth.getToken();
    if (!token) {
      auth.sessionExpired();
      return afterSignIn();
    }
    return next(req.clone({ setHeaders: { Authorization: `Bearer ${token}` } })).pipe(
      catchError((error: HttpErrorResponse) => {
        if (!sessionRefused(error) || !auth.isLoggedIn()) return throwError(() => error);
        auth.sessionExpired(token);
        // The server refused the request before doing anything, so sending it again is safe.
        return retried ? throwError(() => error) : session.ended() ? afterSignIn() : send(true);
      }),
    );
  };

  // What the user asked for waits and is sent once after signing in. Background updates come again by themselves.
  const afterSignIn = (): Observable<HttpEvent<unknown>> => isBackgroundRequest(req.context)
    ? throwError(() => new HttpErrorResponse({ status: 401, url: req.url, error: { error: 'Your session has ended.' } }))
    : session.whenAnswered().pipe(switchMap(signedIn => signedIn ? send(true) : EMPTY));

  return send(false);
};

/** A wrong password in the profile windows is also a 401, but the session is fine then. */
function sessionRefused(error: HttpErrorResponse): boolean {
  if (error.status === 423) return true;
  const message = error.error?.error;
  return error.status === 401 && (typeof message !== 'string' || ['Access token required.', 'Invalid token.'].includes(message));
}
