import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService } from '../../auth/auth.service';
import { LanguageService } from '../../i18n/language.service';
import { WorkspaceShell } from './workspace-shell';
import { WorkspaceTeamAccess } from './workspace-team-access';

describe('WorkspaceShell', () => {
  let http: HttpTestingController;
  let auth: AuthService;

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [WorkspaceShell],
      providers: [
        provideRouter([{ path: 'login', children: [] }]),
        provideHttpClient(),
        provideHttpClientTesting(),
        WorkspaceTeamAccess,
      ],
    });
    http = TestBed.inject(HttpTestingController);
    auth = TestBed.inject(AuthService);
    TestBed.inject(LanguageService).select('en');
  });

  afterEach(() => {
    http.verify();
    TestBed.inject(LanguageService).select('fr');
  });

  function restore(fullName: string | null = 'Fictional Doctor'): void {
    auth.load().subscribe();
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/me').flush({
      id: 'fictional-account',
      username: 'fictional.doctor',
      fullName,
      email: null,
    });
    http.expectOne('/api/auth/setup').flush({ available: false, deploymentMode: 'LOCAL' });
  }

  function respondCapabilities(canManageDeletionPermission = false): void {
    http.expectOne({ method: 'GET', url: '/api/cabinet/deletion-capabilities' }).flush({
      canDeleteRecords: canManageDeletionPermission,
      canManageDeletionPermission,
    });
  }

  function refuseTeamAccess(): void {
    http
      .expectOne({ method: 'GET', url: '/api/cabinet/team/members' })
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
  }

  it('shows Team & Access after the owner roster succeeds even when deletion is unavailable', async () => {
    restore();
    const fixture = TestBed.createComponent(WorkspaceShell);
    fixture.detectChanges();
    const view: HTMLElement = fixture.nativeElement;
    const link = () => view.querySelector('a[href="/workspace/team-access"]');
    respondCapabilities();
    expect(link()).toBeNull();
    http.expectOne({ method: 'GET', url: '/api/cabinet/team/members' }).flush([]);
    await fixture.whenStable();
    expect(link()?.textContent).toContain('Team & Access');
    expect(view.querySelector('a[href="/workspace/deletion-permissions"]')).toBeNull();
    http.expectNone('/api/cabinet/deletion-permissions');
  });

  it('shows Patients and Appointments when the roster denies team management access', async () => {
    restore();
    const fixture = TestBed.createComponent(WorkspaceShell);
    respondCapabilities(true);
    refuseTeamAccess();
    await fixture.whenStable();
    const element: HTMLElement = fixture.nativeElement;
    expect(element.querySelector('header')?.textContent).toContain('Fictional Doctor');
    expect(element.querySelectorAll('nav a').length).toBe(2);
    expect(element.querySelector('nav a[href="/workspace/patients"]')?.textContent?.trim()).toBe(
      'Patients'
    );
    expect(
      element.querySelector('nav a[href="/workspace/appointments"]')?.textContent?.trim()
    ).toBe('Appointments');
    expect(element.querySelector('nav a[href="/workspace/team-access"]')).toBeNull();
    expect(element.querySelector('main router-outlet')).not.toBeNull();
    expect(element.querySelector('app-workspace-prototype')).toBeNull();
    expect(element.querySelector('nav [role="alert"]')).toBeNull();
    expect(element.querySelector('nav button')).toBeNull();
    http.expectNone((request) => request.url.startsWith('/api/patients'));
  });

  it('offers a deliberate roster retry after a transient ownership check failure', async () => {
    restore();
    const fixture = TestBed.createComponent(WorkspaceShell);
    respondCapabilities();
    http
      .expectOne('/api/cabinet/team/members')
      .flush({}, { status: 503, statusText: 'Unavailable' });
    await fixture.whenStable();
    const view: HTMLElement = fixture.nativeElement;
    expect(view.querySelector('a[href="/workspace/team-access"]')).toBeNull();
    expect(view.querySelector('nav [role="alert"]')?.textContent).toContain('Could not load');
    const retry = view.querySelector<HTMLButtonElement>('nav button')!;
    expect(retry).not.toBeNull();
    retry.click();
    retry.click();
    http.expectOne({ method: 'GET', url: '/api/cabinet/team/members' }).flush([]);
    await fixture.whenStable();
    expect(view.querySelector('a[href="/workspace/team-access"]')).not.toBeNull();
    const prescriptionLinks = view.querySelectorAll<HTMLAnchorElement>(
      'nav a[href^="/workspace/prescriptions"]'
    );
    expect(prescriptionLinks).toHaveLength(1);
    expect(prescriptionLinks[0].getAttribute('href')).toBe('/workspace/prescriptions/design');
    expect(prescriptionLinks[0].textContent?.trim()).toBe('Prescription Design');
    expect(view.querySelector('nav')?.textContent).not.toContain('Print blank prescriptions');
    expect(view.querySelector('nav [role="alert"]')).toBeNull();
    http.expectNone((request) => request.method === 'PUT');
  });

  it('uses the actual username when the account has no full name', async () => {
    restore(null);
    const fixture = TestBed.createComponent(WorkspaceShell);
    respondCapabilities();
    refuseTeamAccess();
    await fixture.whenStable();
    expect(fixture.nativeElement.querySelector('header').textContent).toContain('fictional.doctor');
  });

  it('changes workspace labels and document direction without losing the account', async () => {
    restore();
    const fixture = TestBed.createComponent(WorkspaceShell);
    respondCapabilities();
    refuseTeamAccess();
    await fixture.whenStable();
    const element: HTMLElement = fixture.nativeElement;
    const select = element.querySelector('select')!;
    select.value = 'ar';
    select.dispatchEvent(new Event('change'));
    await fixture.whenStable();
    expect(document.documentElement.dir).toBe('rtl');
    expect(document.documentElement.lang).toBe('ar');
    expect(select.getAttribute('aria-label')).toBe('اللغة');
    expect(element.querySelector('nav a')?.textContent).toContain('المرضى');
    expect(element.querySelector('button.logout')?.textContent).toContain('تسجيل الخروج');
    expect(element.textContent).toContain('Fictional Doctor');
    select.value = 'en';
    select.dispatchEvent(new Event('change'));
    await fixture.whenStable();
    expect(document.documentElement.dir).toBe('ltr');
    expect(element.querySelector('nav a')?.textContent).toContain('Patients');
  });

  it('disables duplicate logout, clears the account and navigates to login after CSRF refresh', async () => {
    restore();
    const fixture = TestBed.createComponent(WorkspaceShell);
    respondCapabilities();
    refuseTeamAccess();
    await fixture.whenStable();
    const button: HTMLButtonElement = fixture.nativeElement.querySelector('button.logout');
    button.click();
    fixture.detectChanges();
    expect(button.disabled).toBe(true);
    expect(button.textContent).toContain('Signing out');
    button.click();
    const logout = http.expectOne('/api/auth/logout');
    expect(logout.request.method).toBe('POST');
    logout.flush(null);
    http.expectOne('/api/auth/csrf').flush(null);
    await fixture.whenStable();
    expect(auth.account()).toBeNull();
    expect(TestBed.inject(Router).url).toBe('/login');
    expect(button.disabled).toBe(false);
  });

  it('shows a safe logout error and permits a deliberate retry', async () => {
    restore();
    const fixture = TestBed.createComponent(WorkspaceShell);
    respondCapabilities();
    refuseTeamAccess();
    await fixture.whenStable();
    const element: HTMLElement = fixture.nativeElement;
    const button = element.querySelector<HTMLButtonElement>('button.logout')!;
    button.click();
    http
      .expectOne('/api/auth/logout')
      .flush({ privateDetail: 'must-not-be-visible' }, { status: 503, statusText: 'Unavailable' });
    await fixture.whenStable();
    expect(button.disabled).toBe(false);
    expect(element.querySelector('[role="alert"]')?.textContent).toContain('unavailable');
    expect(element.textContent).not.toContain('must-not-be-visible');
    expect(auth.account()?.username).toBe('fictional.doctor');
    expect(TestBed.inject(Router).url).toBe('/');
    button.click();
    fixture.detectChanges();
    expect(element.querySelector('[role="alert"]')).toBeNull();
    http.expectOne('/api/auth/logout').flush(null);
    http.expectOne('/api/auth/csrf').flush(null);
    await fixture.whenStable();
    expect(TestBed.inject(Router).url).toBe('/login');
  });
});
