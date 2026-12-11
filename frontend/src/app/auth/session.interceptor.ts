import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { Router } from '@angular/router';
import { catchError, throwError } from 'rxjs';
import { AuthService } from './auth.service';

function reportDeveloperFailure(error: HttpErrorResponse): void {
  const body: unknown = error.error;
  if (!body || typeof body !== 'object' || !('diagnostics' in body)) return;
  const details = body.diagnostics;
  if (!details || typeof details !== 'object') return;
  const diagnostics: Record<string, string> = {};
  for (const field of ['exceptionType', 'message', 'stackTrace'] as const) {
    const value: unknown = Object.hasOwn(details, field) ? Reflect.get(details, field) : null;
    if (typeof value === 'string' && value.length > 0) diagnostics[field] = value;
  }
  if (Object.keys(diagnostics).length === 0) return;

  const requestId =
    error.headers.get('X-Request-ID') ??
    ('requestId' in body && typeof body.requestId === 'string' ? body.requestId : null);
  const correlationId =
    'correlationId' in body && typeof body.correlationId === 'string' ? body.correlationId : requestId;
  const code = 'code' in body && typeof body.code === 'string' ? body.code : null;
  // Only a developer envelope opts in. Never log the request, the whole response, or arbitrary fields.
  console.error('HTTP request failed', { requestId, correlationId, status: error.status, code, diagnostics });
}

export const sessionInterceptor: HttpInterceptorFn = (request, next) => {
  const auth = inject(AuthService);
  const router = inject(Router);
  return next(request).pipe(
    catchError((error: unknown) => {
      if (error instanceof HttpErrorResponse && request.url.startsWith('/api/')) {
        reportDeveloperFailure(error);
      }
      if (
        error instanceof HttpErrorResponse &&
        error.status === 401 &&
        auth.account() &&
        request.url !== '/api/auth/login'
      ) {
        auth.clear();
        void router.navigate(['/login'], { queryParams: { expired: 1 } });
      }
      if (
        error instanceof HttpErrorResponse &&
        error.status === 403 &&
        request.url !== '/api/auth/csrf'
      ) {
        // Refresh for a deliberate user retry; never replay unsafe requests automatically.
        auth.refreshCsrf().subscribe({ error: () => undefined });
      }
      return throwError(() => error);
    })
  );
};
