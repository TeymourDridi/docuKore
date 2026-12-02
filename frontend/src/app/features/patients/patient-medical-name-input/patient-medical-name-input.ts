import {
  Component,
  DestroyRef,
  ElementRef,
  OnChanges,
  SimpleChanges,
  computed,
  effect,
  inject,
  input,
  signal,
  untracked,
  viewChild,
  viewChildren,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { COMPOSITION_BUFFER_MODE, FormControl, ReactiveFormsModule } from '@angular/forms';
import {
  EMPTY,
  Observable,
  Subject,
  Subscription,
  catchError,
  defaultIfEmpty,
  defer,
  map,
  of,
  startWith,
  switchMap,
  timer,
} from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { Language } from '../../../i18n/translations';
import {
  isBlankMedicalName,
  isInvalidMedicalName,
  stripMedicalName,
} from '../patient-medical-information/medical-information-validation';

const LOOKUP_DELAY_MS = 180;
const MAX_SUGGESTIONS = 8;

type NameLookup = (query: string, language: Language) => Observable<readonly string[]>;

type LookupContext = {
  readonly control: FormControl<string>;
  readonly language: Language;
  readonly scope: string;
  readonly revision: number;
  readonly lookup: NameLookup;
};
type LookupRequest = { readonly query: string; readonly context: LookupContext };

type LookupResult =
  | { readonly request: LookupRequest; readonly status: 'loading' | 'empty' | 'error' }
  | {
      readonly request: LookupRequest;
      readonly status: 'ready';
      readonly options: readonly string[];
    };

const STATUS_KEYS = {
  loading: 'medicalSuggestionsLoading',
  empty: 'medicalSuggestionsEmpty',
  error: 'medicalSuggestionsError',
} as const;

@Component({
  selector: 'app-patient-medical-name-input',
  imports: [ReactiveFormsModule],
  viewProviders: [{ provide: COMPOSITION_BUFFER_MODE, useValue: true }],
  templateUrl: './patient-medical-name-input.html',
  styleUrl: './patient-medical-name-input.scss',
})
export class PatientMedicalNameInput implements OnChanges {
  readonly control = input.required<FormControl<string>>();
  readonly inputId = input.required<string>();
  readonly label = input.required<string>();
  readonly error = input<string | null>(null);
  readonly busy = input(false);
  readonly lookupEnabled = input(true);
  readonly lookup = input.required<NameLookup>();
  readonly scope = input('');
  readonly revision = input(0);

  protected readonly i18n = inject(LanguageService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly textbox = viewChild.required<ElementRef<HTMLInputElement>>('textbox');
  private readonly optionElements = viewChildren<ElementRef<HTMLElement>>('option');
  private readonly focused = signal(false);
  private readonly dismissedContext = signal<LookupContext | null>(null);
  private readonly composing = signal(false);
  private readonly formUpdate = signal(0);
  private controlSubscription?: Subscription;

  private readonly requests = new Subject<LookupRequest | null>();
  private scheduledRequest: LookupRequest | null = null;
  private readonly latest = signal<LookupResult | null>(null);
  private readonly context = computed<LookupContext>(() => ({
    control: this.control(),
    language: this.i18n.language(),
    scope: this.scope(),
    revision: this.revision(),
    lookup: this.lookup(),
  }));
  private readonly query = computed(() => {
    this.formUpdate();
    const control = this.control();
    const query = stripMedicalName(control.value);
    return control.enabled && !isBlankMedicalName(query) && !isInvalidMedicalName(query)
      ? query
      : '';
  });
  private readonly currentRequest = computed<LookupRequest | null>(() => {
    if (!this.focused() || this.composing() || this.busy() || !this.lookupEnabled()) return null;
    const context = this.context();
    if (this.dismissedContext() === context) return null;
    const query = this.query();
    return query ? { query, context } : null;
  });
  // The live request identity also guards events/results before a signal effect can cancel the work.
  private readonly currentResult = computed(() => {
    const result = this.latest();
    return result?.request === this.currentRequest() ? result : null;
  });

  protected readonly options = computed(() => {
    const result = this.currentResult();
    return result?.status === 'ready' ? result.options : [];
  });
  protected readonly statusKey = computed(() => {
    const result = this.currentResult();
    return result && result.status !== 'ready' ? STATUS_KEYS[result.status] : null;
  });
  protected readonly activeIndex = signal(-1);
  protected readonly activeOptionId = computed(() =>
    this.options()[this.activeIndex()] === undefined ? null : this.optionId(this.activeIndex())
  );
  protected readonly listboxId = computed(() => `${this.inputId()}-suggestions`);
  protected readonly errorId = computed(() => `${this.inputId()}-error`);

  constructor() {
    this.requests
      .pipe(
        switchMap((request) =>
          request
            ? timer(LOOKUP_DELAY_MS).pipe(
                switchMap(() =>
                  request === this.currentRequest() ? this.fetchNames(request) : EMPTY
                )
              )
            : EMPTY
        ),
        takeUntilDestroyed()
      )
      .subscribe((result) => {
        if (result.request === this.currentRequest()) this.latest.set(result);
      });

    effect(() => {
      this.i18n.language();
      untracked(() => this.synchronizeLookup());
    });
  }

  ngOnChanges(changes: SimpleChanges<PatientMedicalNameInput>): void {
    if (changes.control) {
      this.controlSubscription?.unsubscribe();
      this.controlSubscription = this.control()
        .valueChanges.pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe(() => {
          this.formUpdate.update((value) => value + 1);
          this.synchronizeLookup();
        });
    }
    this.synchronizeLookup();
  }

  focus(): void {
    this.textbox().nativeElement.focus();
  }

  protected onFocus(): void {
    this.dismissedContext.set(null);
    this.focused.set(true);
    this.synchronizeLookup();
  }

  protected onBlur(): void {
    this.focused.set(false);
    this.composing.set(false);
    this.synchronizeLookup();
  }

  protected onInput(): void {
    if (this.composing()) return;
    this.dismissedContext.set(null);
    this.synchronizeLookup();
  }

  protected onCompositionStart(): void {
    this.composing.set(true);
    this.synchronizeLookup();
  }

  protected onCompositionEnd(): void {
    this.composing.set(false);
    this.onInput();
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (event.isComposing || event.keyCode === 229 || this.composing()) return;
    this.synchronizeLookup();
    if (event.key === 'Escape' && this.currentRequest()) {
      event.preventDefault();
      this.dismiss();
      return;
    }

    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
    const count = this.options().length;
    if (count === 0) return;

    const active = this.activeIndex();
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault();
      const delta = event.key === 'ArrowDown' ? 1 : -1;
      const next = active === -1 && delta === -1 ? count - 1 : (active + delta + count) % count;
      this.activeIndex.set(next);
      this.optionElements()[next]?.nativeElement.scrollIntoView?.({ block: 'nearest' });
    } else if (event.key === 'Enter') {
      const value = this.options()[active];
      if (value === undefined) return;
      event.preventDefault();
      this.chooseOption(value);
    }
  }

  protected chooseOption(value: string): void {
    if (!this.options().includes(value)) return;
    this.dismiss();
    const control = this.control();
    control.markAsDirty();
    control.setValue(value);
  }

  protected optionId(index: number): string {
    return `${this.listboxId()}-${index}`;
  }

  private dismiss(): void {
    this.dismissedContext.set(this.context());
    this.synchronizeLookup();
  }

  private synchronizeLookup(): void {
    const request = this.currentRequest();
    if (request === this.scheduledRequest) return;
    this.scheduledRequest = request;
    this.activeIndex.set(-1);
    this.latest.set(null);
    this.requests.next(request);
  }

  private fetchNames(request: LookupRequest): Observable<LookupResult> {
    const {
      query,
      context: { lookup, language },
    } = request;
    const empty: LookupResult = { request, status: 'empty' };
    const loading: LookupResult = { request, status: 'loading' };
    return defer(() => lookup(query, language)).pipe(
      map((names): LookupResult => {
        const options = distinctNames(names, language);
        return options.length ? { request, status: 'ready', options } : empty;
      }),
      defaultIfEmpty(empty),
      catchError(() => of<LookupResult>({ request, status: 'error' })),
      startWith(loading)
    );
  }
}

function distinctNames(names: readonly string[], language: Language): readonly string[] {
  const seen = new Set<string>();
  const options: string[] = [];
  for (const name of names) {
    const key = name.toLocaleLowerCase(language);
    if (isBlankMedicalName(name) || seen.has(key)) continue;
    seen.add(key);
    options.push(name);
    if (options.length === MAX_SUGGESTIONS) break;
  }
  return options;
}
