import { HttpErrorResponse } from '@angular/common/http';
import { Component, DestroyRef, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Subject, finalize, takeUntil } from 'rxjs';
import { AuthService } from './auth.service';
import { authError } from './auth-errors';
import { LanguageService } from '../i18n/language.service';
import { TranslationKey } from '../i18n/translations';

@Component({
  selector: 'app-login',
  imports: [ReactiveFormsModule, RouterLink],
  templateUrl: './login.html',
  styles: [
    'form > label:first-child { margin-top: 0; }',
    '.verification-resend { margin-top: 0.75rem; white-space: normal; }',
    '.card-footer:first-of-type { margin-top: 1.25rem; padding-top: 1.15rem; border-top: 1px solid var(--dk-border); }',
    '.card-footer + .card-footer { margin-top: 0.65rem; }',
  ],
})
export class Login {
  protected readonly i18n = inject(LanguageService);
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);
  private readonly route = inject(ActivatedRoute);
  protected readonly created = this.route.snapshot.queryParamMap.has('created');
  protected readonly expired = this.route.snapshot.queryParamMap.has('expired');
  protected readonly busy = signal(false);
  protected readonly error = signal<TranslationKey | null>(null);
  protected readonly form = inject(FormBuilder).nonNullable.group({
    username: ['', [Validators.required, Validators.maxLength(255)]],
    password: ['', Validators.required],
  });

  private readonly clearResend = new Subject<void>();
  protected readonly verificationEmail = signal<string | null>(null);
  protected readonly resendBusy = signal(false);
  protected readonly resendAccepted = signal(false);
  protected readonly resendError = signal<TranslationKey | null>(null);

  constructor() {
    this.form.controls.username.valueChanges
      .pipe(takeUntilDestroyed())
      .subscribe(() => this.clearVerificationRecovery());
  }

  protected submit(): void {
    if (this.busy()) return;
    if (this.form.invalid) {
      this.form.markAllAsTouched();
      this.error.set('loginInvalidInput');
      return;
    }
    this.clearVerificationRecovery();
    this.error.set(null);
    this.busy.set(true);
    const input = this.form.getRawValue();
    this.auth
      .login(input.username, input.password)
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        finalize(() => this.busy.set(false))
      )
      .subscribe({
        next: () => {
          this.form.controls.password.reset();
          void this.router.navigateByUrl('/workspace');
        },
        error: (error: unknown) => {
          if (this.form.controls.password.value === input.password) {
            this.form.controls.password.reset();
          }
          if (this.form.controls.username.value !== input.username) return;
          const response: unknown = error instanceof HttpErrorResponse ? error.error : null;
          if (
            error instanceof HttpErrorResponse &&
            error.status === 401 &&
            response !== null &&
            typeof response === 'object' &&
            'code' in response &&
            response.code === 'EMAIL_NOT_VERIFIED'
          ) {
            this.verificationEmail.set(input.username);
            return;
          }
          this.error.set(authError(error, true));
        },
      });
  }

  protected resendVerification(): void {
    const email = this.verificationEmail();
    if (!email || this.resendBusy()) return;
    this.resendError.set(null);
    this.resendAccepted.set(false);
    this.resendBusy.set(true);
    this.auth
      .resendVerification(email)
      .pipe(
        takeUntil(this.clearResend),
        takeUntilDestroyed(this.destroyRef),
        finalize(() => this.resendBusy.set(false))
      )
      .subscribe({
        next: () => this.resendAccepted.set(true),
        error: (error: unknown) => {
          if (error instanceof HttpErrorResponse && error.status === 0) {
            this.resendError.set('loginResendNetworkError');
          } else if (error instanceof HttpErrorResponse && error.status === 403) {
            this.resendError.set('csrfError');
          } else {
            this.resendError.set('loginResendUnavailable');
          }
        },
      });
  }

  private clearVerificationRecovery(): void {
    this.clearResend.next();
    this.verificationEmail.set(null);
    this.resendAccepted.set(false);
    this.resendError.set(null);
  }
}
