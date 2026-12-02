import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component } from '@angular/core';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { LanguageService } from '../i18n/language.service';
import { AuthService } from './auth.service';
import { Login } from './login';
import { Setup } from './setup';
import { VerifyEmail } from './verify-email';

@Component({ template: '' })
class Destination {}

const email = 'doctor@example.test';
const password = 'fictional-correct-password';

function fill(page: HTMLElement, name: string, value: string): void {
  const input = page.querySelector<HTMLInputElement>(`input[formControlName="${name}"]`);
  if (!input) throw new Error('Missing form input');
  input.value = value;
  input.dispatchEvent(new Event('input'));
}

function submit(page: HTMLElement): void {
  page
    .querySelector('form')
    ?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
}

function resendButton(page: HTMLElement): HTMLButtonElement {
  const button = page.querySelector<HTMLButtonElement>('button[type="button"]');
  if (!button) throw new Error('Missing verification resend action');
  return button;
}

async function rejectUnverified(page: HTMLElement): Promise<void> {
  fill(page, 'username', email);
  fill(page, 'password', password);
  submit(page);
  TestBed.inject(HttpTestingController)
    .expectOne('/api/auth/login')
    .flush({ code: 'EMAIL_NOT_VERIFIED' }, { status: 401, statusText: 'Unauthorized' });
  await TestBed.tick();
}

function expectResend() {
  const http = TestBed.inject(HttpTestingController);
  http.expectOne('/api/auth/csrf').flush(null);
  const request = http.expectOne('/api/auth/resend-verification');
  expect(request.request.method).toBe('POST');
  expect(request.request.body).toEqual({ email });
  return request;
}

describe('Authentication pages', () => {
  beforeEach(() => {
    localStorage.clear();
    TestBed.configureTestingModule({
      providers: [
        provideRouter([
          { path: 'login', component: Login },
          { path: 'verify-email', component: VerifyEmail },
          { path: 'workspace', component: Destination },
        ]),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
  });
  afterEach(() => TestBed.inject(HttpTestingController).verify());

  it.each(['fr', 'en', 'ar'] as const)(
    'explains invalid login fields without requesting a password confirmation in %s',
    async (language) => {
      const i18n = TestBed.inject(LanguageService);
      i18n.select(language);
      const fixture = TestBed.createComponent(Login);
      await fixture.whenStable();
      const page = fixture.nativeElement as HTMLElement;

      submit(page);
      await fixture.whenStable();

      expect(page.querySelector('[role="alert"]')?.textContent).toContain(
        i18n.text('loginInvalidInput')
      );
      expect(page.querySelector('[role="alert"]')?.textContent).not.toContain(
        i18n.text('invalidInput')
      );
      TestBed.inject(HttpTestingController).expectNone(() => true);
    }
  );

  it('shows generic login failure, clears password and allows retry', async () => {
    const fixture = TestBed.createComponent(Login);
    await fixture.whenStable();
    const page = fixture.nativeElement as HTMLElement;
    fill(page, 'username', 'doctor');
    fill(page, 'password', 'fictional-wrong-password');
    page
      .querySelector('form')
      ?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await fixture.whenStable();
    expect(page.querySelector('button[type="submit"]')?.hasAttribute('disabled')).toBe(true);
    TestBed.inject(HttpTestingController)
      .expectOne('/api/auth/login')
      .flush({}, { status: 401, statusText: 'Unauthorized' });
    await fixture.whenStable();
    expect(page.querySelector('[role="alert"]')?.textContent).toContain('Identifiants');
    expect(page.querySelector<HTMLInputElement>('input[type="password"]')?.value).toBe('');
    expect(page.querySelector('button[type="submit"]')?.hasAttribute('disabled')).toBe(false);
    expect(page.querySelector('button[type="button"]')).toBeNull();
  });

  it('resends once per click sequence, then signs in only after following the verification link', async () => {
    TestBed.inject(LanguageService).select('en');
    const harness = await RouterTestingHarness.create('/login');
    const page = harness.routeNativeElement!;
    const http = TestBed.inject(HttpTestingController);
    const auth = TestBed.inject(AuthService);
    const router = TestBed.inject(Router);
    await rejectUnverified(page);
    expect(page.querySelector('[role="alert"]')?.textContent).toContain('not been confirmed');
    expect(page.querySelector<HTMLInputElement>('#password')?.value).toBe('');
    expect(auth.account()).toBeNull();
    expect(router.url).toBe('/login');
    http.expectNone('/api/auth/me');

    submit(page);
    TestBed.tick();
    http.expectNone('/api/auth/login');
    const resend = resendButton(page);
    resend.click();
    resend.click();
    TestBed.tick();
    expect(resend.disabled).toBe(true);
    const request = expectResend();
    http.expectNone('/api/auth/login');
    request.flush({ status: 'ACCEPTED' }, { status: 202, statusText: 'Accepted' });
    TestBed.tick();
    const status = page.querySelector('[role="status"]')?.textContent;
    expect(status).toContain('does not confirm');
    expect(status).toContain('wait');
    expect(auth.account()).toBeNull();

    const token = 'A'.repeat(43);
    await harness.navigateByUrl(`/verify-email#token=${token}`, VerifyEmail);
    http.expectOne('/api/auth/csrf').flush(null);
    const verification = http.expectOne('/api/auth/verify-email');
    expect(verification.request.body).toEqual({ token });
    verification.flush({ registrationId: 'registration', cabinetId: 'cabinet', status: 'ACTIVE' });
    TestBed.tick();
    http.expectNone('/api/auth/me');
    expect(auth.account()).toBeNull();
    harness.routeNativeElement?.querySelector<HTMLAnchorElement>('a[href="/login"]')?.click();
    await harness.fixture.whenStable();
    expect(router.url).toBe('/login');
    const login = harness.routeNativeElement!;
    fill(login, 'username', email);
    fill(login, 'password', password);
    submit(login);
    http.expectOne('/api/auth/login').flush({ authenticated: true });
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/me').flush({ id: 'doctor', username: email, fullName: null, email });
    await harness.fixture.whenStable();
    expect(auth.account()?.email).toBe(email);
    expect(router.url).toBe('/workspace');
  });

  it('reports an interrupted request and an unavailable response without automatically resending', async () => {
    TestBed.inject(LanguageService).select('en');
    const fixture = TestBed.createComponent(Login);
    await fixture.whenStable();
    const page = fixture.nativeElement as HTMLElement;
    await rejectUnverified(page);
    resendButton(page).click();
    expectResend().error(new ProgressEvent('error'));
    TestBed.tick();
    expect(page.querySelector('.error[role="alert"]')?.textContent).toContain('connection');
    expect(resendButton(page).disabled).toBe(false);
    TestBed.inject(HttpTestingController).expectNone('/api/auth/csrf');

    resendButton(page).click();
    expectResend().flush({ code: 'UNAVAILABLE' }, { status: 503, statusText: 'Unavailable' });
    TestBed.tick();
    expect(page.querySelector('.error[role="alert"]')?.textContent).toContain('try again');
    expect(resendButton(page).disabled).toBe(false);
  });

  it('does not show recovery for an identity edited before the login response arrives', async () => {
    const fixture = TestBed.createComponent(Login);
    await fixture.whenStable();
    const page = fixture.nativeElement as HTMLElement;
    fill(page, 'username', email);
    fill(page, 'password', password);
    submit(page);
    fill(page, 'username', 'other@example.test');
    fill(page, 'password', 'fictional-new-password');
    TestBed.inject(HttpTestingController)
      .expectOne('/api/auth/login')
      .flush({ code: 'EMAIL_NOT_VERIFIED' }, { status: 401, statusText: 'Unauthorized' });
    TestBed.tick();
    expect(page.querySelector('button[type="button"]')).toBeNull();
    expect(page.querySelector<HTMLInputElement>('#password')?.value).toBe('fictional-new-password');
  });

  it('uses Arabic RTL and cancels resend feedback after the login identity changes', async () => {
    TestBed.inject(LanguageService).select('ar');
    const fixture = TestBed.createComponent(Login);
    await fixture.whenStable();
    const page = fixture.nativeElement as HTMLElement;
    await rejectUnverified(page);
    expect(document.documentElement.dir).toBe('rtl');
    expect(resendButton(page).textContent).toContain('إرسال');
    resendButton(page).click();
    const request = expectResend();
    fill(page, 'username', 'other@example.test');
    TestBed.tick();
    expect(page.querySelector('button[type="button"]')).toBeNull();
    expect(request.cancelled).toBe(true);
  });

  it('does not submit invalid setup and explains password requirements', async () => {
    const fixture = TestBed.createComponent(Setup);
    await fixture.whenStable();
    const page = fixture.nativeElement as HTMLElement;
    fill(page, 'username', 'doctor');
    fill(page, 'fullName', 'Fictional Doctor');
    fill(page, 'password', 'short');
    fill(page, 'confirmation', 'different');
    page
      .querySelector('form')
      ?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await fixture.whenStable();
    expect(page.querySelector('[role="alert"]')).not.toBeNull();
    const passwordInput = page.querySelector<HTMLInputElement>('#password');
    expect(passwordInput?.getAttribute('aria-invalid')).toBe('true');
    expect(passwordInput?.getAttribute('aria-describedby')).toBe(
      'password-help setup-password-error'
    );
    expect(page.querySelector('#password-help')?.textContent).toContain('12');
    expect(page.querySelector('#password-help')?.textContent).toContain('72');
    expect(page.querySelector('#password-help')?.textContent).toContain('UTF-8');
    expect(page.querySelector('#setup-password-error')?.textContent).toContain(
      TestBed.inject(LanguageService).text('registrationPasswordError')
    );
    expect(page.querySelector('#confirmation')?.getAttribute('aria-invalid')).toBe('true');
    expect(page.querySelector('#confirmation')?.getAttribute('aria-describedby')).toBe(
      'setup-confirmation-error'
    );
    TestBed.inject(HttpTestingController).expectNone('/api/auth/setup');
  });

  it('links setup name and username errors after submission and clears them when corrected', async () => {
    const fixture = TestBed.createComponent(Setup);
    await fixture.whenStable();
    const page = fixture.nativeElement as HTMLElement;
    const name = page.querySelector<HTMLInputElement>('#fullName');
    const username = page.querySelector<HTMLInputElement>('#username');
    expect(name?.getAttribute('aria-invalid')).toBe('false');
    expect(username?.getAttribute('aria-describedby')).toBe('username-help');
    expect(page.querySelector('.field-error')).toBeNull();

    fill(page, 'fullName', '   ');
    fill(page, 'username', '.doctor');
    fill(page, 'password', password);
    fill(page, 'confirmation', password);
    submit(page);
    await fixture.whenStable();

    expect(name?.getAttribute('aria-invalid')).toBe('true');
    expect(name?.getAttribute('aria-describedby')).toBe('setup-name-error');
    expect(page.querySelector('#setup-name-error')?.textContent).toContain(
      TestBed.inject(LanguageService).text('setupNameError')
    );
    expect(username?.getAttribute('aria-invalid')).toBe('true');
    expect(username?.getAttribute('aria-describedby')).toBe('username-help setup-username-error');
    expect(page.querySelector('#setup-username-error')).not.toBeNull();
    TestBed.inject(HttpTestingController).expectNone('/api/auth/setup');

    fill(page, 'fullName', 'Fictional Doctor');
    fill(page, 'username', 'doctor');
    await fixture.whenStable();
    expect(name?.getAttribute('aria-invalid')).toBe('false');
    expect(name?.getAttribute('aria-describedby')).toBeNull();
    expect(username?.getAttribute('aria-invalid')).toBe('false');
    expect(username?.getAttribute('aria-describedby')).toBe('username-help');
    expect(page.querySelector('.field-error')).toBeNull();
  });
});
