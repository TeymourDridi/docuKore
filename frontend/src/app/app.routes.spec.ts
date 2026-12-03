import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { Account } from './auth/auth.service';

const doctor: Account = {
  id: '10000000-0000-4000-8000-000000000001',
  username: 'fictional.doctor',
  fullName: 'Fictional Doctor',
  email: null,
};

describe('Application shell routes', () => {
  let http: HttpTestingController;
  let router: Router;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    router = TestBed.inject(Router);
  });

  afterEach(() => http.verify());

  function fill(page: HTMLElement, name: string, value: string): void {
    const input = page.querySelector<HTMLInputElement>(`input[formControlName="${name}"]`)!;
    input.value = value;
    input.dispatchEvent(new Event('input'));
  }

  async function respond(account: Account | null, available: boolean): Promise<void> {
    const csrf = await vi.waitFor(() => http.expectOne('/api/auth/csrf'));
    csrf.flush(null);
    const me = http.expectOne('/api/auth/me');
    if (account) me.flush(account);
    else me.flush({}, { status: 401, statusText: 'Unauthorized' });
    http.expectOne('/api/auth/setup').flush({ available, deploymentMode: 'LOCAL' });
    await Promise.resolve();
  }

  function expectPublicPage(harness: RouterTestingHarness, selector: string): void {
    const page = harness.routeNativeElement;
    expect(page?.matches('app-public-shell')).toBe(true);
    expect(page?.querySelector(selector)).not.toBeNull();
    expect(page?.querySelector('app-workspace-shell, app-workspace-prototype')).toBeNull();
  }

  function expectPatientWorkspace(harness: RouterTestingHarness, probeTeam = true): void {
    const page = harness.routeNativeElement;
    expect(router.url).toBe('/workspace/patients');
    expect(page?.matches('app-workspace-shell')).toBe(true);
    expect(page?.querySelector('app-patient-list')).not.toBeNull();
    expect(
      page?.querySelector('app-public-shell, app-workspace, app-workspace-prototype')
    ).toBeNull();
    http.expectOne('/api/cabinet/deletion-capabilities').flush({
      canDeleteRecords: false,
      canManageDeletionPermission: false,
    });
    if (probeTeam) {
      http
        .expectOne({ method: 'GET', url: '/api/cabinet/team/members' })
        .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    } else {
      http.expectNone('/api/cabinet/team/members');
    }
    http
      .expectOne((request) => request.url === '/api/patients')
      .flush({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
  }

  for (const { url, available, selector } of [
    { url: '/login', available: false, selector: 'app-login' },
    { url: '/setup', available: true, selector: 'app-setup' },
  ]) {
    it(`wraps signed-out ${url} in the public shell`, async () => {
      const harness = await RouterTestingHarness.create();
      const navigation = harness.navigateByUrl(url);
      await respond(null, available);
      await navigation;
      expect(router.url).toBe(url);
      expectPublicPage(harness, selector);
    });
  }

  it('wraps registration in the public shell without an account or first-run guard', async () => {
    const harness = await RouterTestingHarness.create();
    await harness.navigateByUrl('/register');
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/setup').flush({ available: true, deploymentMode: 'LOCAL' });
    await harness.fixture.whenStable();
    expect(router.url).toBe('/register');
    expectPublicPage(harness, 'app-register');
    expect(
      harness.routeNativeElement?.querySelector('input[formControlName="username"]')
    ).not.toBeNull();
    http.expectNone('/api/auth/me');
  });

  it('wraps email verification in the public shell without requiring a session', async () => {
    const harness = await RouterTestingHarness.create();
    await harness.navigateByUrl('/verify-email');
    expect(router.url).toBe('/verify-email');
    expectPublicPage(harness, 'app-verify-email');
    expect(harness.routeNativeElement?.querySelector('[role="alert"]')).not.toBeNull();
    http.expectNone('/api/auth/me');
    http.expectNone('/api/auth/setup');
  });

  for (const { url, available, destination, selector } of [
    { url: '/login', available: true, destination: '/setup', selector: 'app-setup' },
    { url: '/setup', available: false, destination: '/login', selector: 'app-login' },
  ]) {
    it(`preserves the signed-out guard redirect from ${url} to ${destination}`, async () => {
      const harness = await RouterTestingHarness.create();
      const navigation = harness.navigateByUrl(url);
      await respond(null, available);
      await respond(null, available);
      await navigation;
      expect(router.url).toBe(destination);
      expectPublicPage(harness, selector);
    });
  }

  for (const url of ['/login', '/setup']) {
    it(`redirects authenticated ${url} access to the patient workspace`, async () => {
      const harness = await RouterTestingHarness.create();
      const navigation = harness.navigateByUrl(url);
      await respond(doctor, false);
      await respond(doctor, false);
      await navigation;
      expectPatientWorkspace(harness);
    });
  }

  for (const { account, available, destination, selector } of [
    { account: null, available: true, destination: '/setup', selector: 'app-setup' },
    { account: null, available: false, destination: '/login', selector: 'app-login' },
    { account: doctor, available: false, destination: '/workspace/patients', selector: null },
  ]) {
    it(`preserves the entry redirect to ${destination}`, async () => {
      const harness = await RouterTestingHarness.create();
      await harness.navigateByUrl('/');
      await respond(account, available);
      await respond(account, available);
      await harness.fixture.whenStable();
      harness.detectChanges();
      expect(router.url).toBe(destination);
      if (selector) expectPublicPage(harness, selector);
      else expectPatientWorkspace(harness);
    });
  }

  it('redirects authorized workspace entry to the real patient-list child without the prototype', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace');
    await respond(doctor, false);
    await navigation;
    expectPatientWorkspace(harness);
  });

  it('submits the existing login page and reaches the patient workspace', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/login');
    await respond(null, false);
    await navigation;
    const page = harness.routeNativeElement!;
    fill(page, 'username', doctor.username);
    fill(page, 'password', 'fictional-valid-password');
    page
      .querySelector('form')!
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    http.expectOne('/api/auth/login').flush({ authenticated: true });
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/me').flush(doctor);
    await respond(doctor, false);
    await harness.fixture.whenStable();
    harness.detectChanges();
    expectPatientWorkspace(harness);
  });

  it('submits the existing setup page and returns to public login with the created notice', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/setup');
    await respond(null, true);
    await navigation;
    const page = harness.routeNativeElement!;
    fill(page, 'username', doctor.username);
    fill(page, 'fullName', doctor.fullName!);
    fill(page, 'password', 'fictional-valid-password');
    fill(page, 'confirmation', 'fictional-valid-password');
    page
      .querySelector('form')!
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    const setup = http.expectOne('/api/auth/setup');
    expect(setup.request.method).toBe('POST');
    setup.flush(null);
    await respond(null, false);
    await harness.fixture.whenStable();
    harness.detectChanges();
    expect(router.url).toBe('/login?created=1');
    expectPublicPage(harness, 'app-login');
    expect(harness.routeNativeElement?.querySelector('.notice')).not.toBeNull();
  });

  it('opens an authorized patient deep link with an accessible active navigation item', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/patients');
    await respond(doctor, false);
    await navigation;
    expectPatientWorkspace(harness);
    expect(harness.routeNativeElement?.querySelector('nav a')?.getAttribute('aria-current')).toBe(
      'page'
    );
  });

  it('opens an authenticated Appointments deep link with an accessible active sidebar link', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/appointments');
    await respond(doctor, false);
    await navigation;
    expect(router.url).toBe('/workspace/appointments');
    const page = harness.routeNativeElement;
    expect(page?.matches('app-workspace-shell')).toBe(true);
    expect(page?.querySelector('main app-agenda-day')).not.toBeNull();
    expect(
      page?.querySelector('nav a[href="/workspace/appointments"]')?.getAttribute('aria-current')
    ).toBe('page');
    http.expectOne('/api/cabinet/deletion-capabilities').flush({
      canDeleteRecords: false,
      canManageDeletionPermission: false,
    });
    http
      .expectOne('/api/cabinet/team/members')
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    http.expectOne({ method: 'GET', url: '/api/appointments/context' }).flush({
      timeZone: null,
      today: null,
      canWrite: false,
      canInitializeTimeZone: false,
    });
  });

  it('redirects signed-out Appointments access without requesting appointment data', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/appointments');
    await respond(null, false);
    await respond(null, false);
    await navigation;
    expect(router.url).toBe('/login?expired=1');
    expectPublicPage(harness, 'app-login');
    http.expectNone((request) => request.url.startsWith('/api/appointments'));
  });

  it('opens a Team Access deep link after a single successful owner roster request', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/team-access');
    await respond(doctor, false);
    const roster = await vi.waitFor(() =>
      http.expectOne({ method: 'GET', url: '/api/cabinet/team/members' })
    );
    roster.flush([]);
    await navigation;
    http.expectOne('/api/cabinet/deletion-capabilities').flush({
      canDeleteRecords: false,
      canManageDeletionPermission: false,
    });
    harness.detectChanges();
    expect(router.url).toBe('/workspace/team-access');
    const page = harness.routeNativeElement;
    expect(page?.matches('app-workspace-shell')).toBe(true);
    expect(page?.querySelector('app-team-access')).not.toBeNull();
    expect(
      page?.querySelector('nav a[href="/workspace/team-access"]')?.getAttribute('aria-current')
    ).toBe('page');
    http.expectNone('/api/cabinet/team/members');
  });

  it('redirects a non-owner Team Access deep link to Patients', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/team-access');
    await respond(doctor, false);
    const roster = await vi.waitFor(() =>
      http.expectOne({ method: 'GET', url: '/api/cabinet/team/members' })
    );
    roster.flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    await respond(doctor, false);
    await navigation;
    expectPatientWorkspace(harness, false);
    expect(harness.routeNativeElement?.querySelector('app-team-access')).toBeNull();
    expect(
      harness.routeNativeElement?.querySelector('a[href="/workspace/team-access"]')
    ).toBeNull();
  });

  it('shows loading during Team Access navigation and permits retrying a temporary roster failure', async () => {
    const harness = await RouterTestingHarness.create();
    const workspace = harness.navigateByUrl('/workspace/patients');
    await respond(doctor, false);
    await workspace;
    expectPatientWorkspace(harness);

    const navigation = harness.navigateByUrl('/workspace/team-access');
    const roster = await vi.waitFor(() =>
      http.expectOne({ method: 'GET', url: '/api/cabinet/team/members' })
    );
    harness.detectChanges();
    const status = () =>
      harness.routeNativeElement?.querySelector('main > [role="status"]')?.textContent?.trim();
    expect(status()).toBeTruthy();
    roster.flush({ code: 'UNAVAILABLE' }, { status: 503, statusText: 'Unavailable' });
    await navigation;
    expect(router.url).toBe('/workspace/team-access');
    const team = harness.routeNativeElement?.querySelector('app-team-access');
    expect(team?.querySelector('[role="alert"]')).not.toBeNull();
    http.expectNone('/api/cabinet/team/members');

    team?.querySelector('button')?.click();
    http.expectOne({ method: 'GET', url: '/api/cabinet/team/members' }).flush([]);
    harness.detectChanges();
    expect(
      harness.routeNativeElement?.querySelector('nav a[href="/workspace/team-access"]')
    ).not.toBeNull();
    expect(team?.querySelector('[role="alert"]')).toBeNull();
  });

  it('does not route the former standalone deletion-permissions URL to a workspace page', async () => {
    const harness = await RouterTestingHarness.create();
    await harness.navigateByUrl('/workspace/deletion-permissions');
    expect(router.url).toBe('/');
    expectPublicPage(harness, 'app-entry');
    await respond(null, false);
    await respond(null, false);
    await harness.fixture.whenStable();
    expect(router.url).toBe('/login');
    http.expectNone('/api/cabinet/team/members');
  });

  it('does not request a team roster for a signed-out Team Access deep link', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/team-access');
    await respond(null, false);
    await respond(null, false);
    await navigation;
    expect(router.url).toBe('/login?expired=1');
    expectPublicPage(harness, 'app-login');
    http.expectNone('/api/cabinet/team/members');
  });

  it('opens an authorized patient record deep link inside the workspace shell', async () => {
    const id = '11111111-1111-4111-8111-111111111111';
    const url = `/workspace/patients/${id}`;
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl(url);
    await respond(doctor, false);
    await navigation;
    expect(router.url).toBe(url);
    expect(harness.routeNativeElement?.matches('app-workspace-shell')).toBe(true);
    expect(harness.routeNativeElement?.querySelector('app-patient-detail')).not.toBeNull();
    expect(harness.routeNativeElement?.querySelector('app-patient-list')).toBeNull();
    http.expectOne('/api/cabinet/deletion-capabilities').flush({
      canDeleteRecords: false,
      canManageDeletionPermission: false,
    });
    http.expectOne('/api/cabinet/team/members').flush([]);
    const request = http.expectOne(`/api/patients/${id}`);
    expect(request.request.method).toBe('GET');
    request.flush({
      id,
      patientNumber: 'P-000123',
      firstName: 'Fictional',
      familyName: 'Patient',
      phone: null,
      dateOfBirth: null,
      initialNote: null,
      createdAt: '2024-06-16T00:01:00Z',
    });
    harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('app-patient-detail')?.textContent).toContain(
      'P-000123'
    );
    http.expectOne({ method: 'GET', url: `/api/patients/${id}/allergies` }).flush([]);
    http.expectOne({ method: 'GET', url: `/api/patients/${id}/conditions` }).flush([]);
    const history = http.expectOne(`/api/patients/${id}/consultations?page=0&size=20`);
    expect(history.request.method).toBe('GET');
    history.flush({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
    harness.detectChanges();
    expect(
      harness.routeNativeElement?.querySelector('app-patient-consultation-history')
    ).not.toBeNull();
  });

  it('redirects signed-out patient record access without requesting a record', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl(
      '/workspace/patients/11111111-1111-4111-8111-111111111111'
    );
    await respond(null, false);
    await respond(null, false);
    await navigation;
    expect(router.url).toBe('/login?expired=1');
    expectPublicPage(harness, 'app-login');
    http.expectNone((request) => request.url.startsWith('/api/patients'));
  });

  it('redirects unauthorized direct patient-list access to expired-session login', async () => {
    const harness = await RouterTestingHarness.create();
    const navigation = harness.navigateByUrl('/workspace/patients');
    await respond(null, false);
    await respond(null, false);
    await navigation;
    expect(router.url).toBe('/login?expired=1');
    expectPublicPage(harness, 'app-login');
    expect(harness.routeNativeElement?.querySelector('app-patient-list')).toBeNull();
    http.expectNone((request) => request.url.startsWith('/api/patients'));
  });
});
