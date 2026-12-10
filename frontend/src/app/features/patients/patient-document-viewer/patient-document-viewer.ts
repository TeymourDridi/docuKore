import {
  Component,
  DestroyRef,
  ElementRef,
  afterNextRender,
  computed,
  inject,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { LanguageService } from '../../../i18n/language.service';
import { PatientDocumentApi } from '../patient-document-api';
import { PatientDocument } from '../patient-document.model';
import { PatientDocumentPdf } from './patient-document-pdf';

@Component({
  selector: 'app-patient-document-viewer',
  templateUrl: './patient-document-viewer.html',
  styleUrl: './patient-document-viewer.scss',
  imports: [PatientDocumentPdf],
})
export class PatientDocumentViewer {
  readonly document = input.required<PatientDocument>();
  readonly trigger = input.required<HTMLElement>();
  readonly closed = output<void>();
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PatientDocumentApi);
  private readonly dialog = viewChild.required<ElementRef<HTMLDialogElement>>('dialog');
  private readonly closeButton = viewChild.required<ElementRef<HTMLButtonElement>>('closeButton');
  protected readonly source = computed(() =>
    this.api.contentUrl(this.document().patientId, this.document().id)
  );
  protected readonly download = computed(() =>
    this.api.downloadUrl(this.document().patientId, this.document().id)
  );
  protected readonly loading = signal(true);
  protected readonly failed = signal(false);
  protected readonly visible = signal(true);
  protected readonly scale = signal(1);
  protected readonly naturalWidth = signal<number | null>(null);
  protected imageLoaded(event: Event): void {
    this.naturalWidth.set((event.target as HTMLImageElement).naturalWidth);
    this.loading.set(false);
  }
  protected readonly enlarged = signal(false);
  constructor() {
    const destroy = inject(DestroyRef);
    afterNextRender(() => {
      this.dialog().nativeElement.showModal();
      this.closeButton().nativeElement.focus();
    });
    destroy.onDestroy(() => {
      const dialog = this.dialog().nativeElement;
      if (dialog.open) dialog.close();
      if (this.trigger().isConnected) this.trigger().focus();
    });
  }
  protected close(event?: Event): void {
    event?.preventDefault();
    this.visible.set(false);
    this.dialog().nativeElement.close();
    this.closed.emit();
  }
  protected retry(): void {
    this.failed.set(false);
    this.loading.set(true);
    this.visible.set(false);
    queueMicrotask(() => this.visible.set(true));
  }
  protected zoom(delta: number): void {
    this.enlarged.set(true);
    this.scale.update((value) => Math.max(0.1, value + delta));
  }
  protected reset(): void {
    this.scale.set(1);
    this.enlarged.set(false);
  }
  protected date(value: string): string {
    return new Intl.DateTimeFormat(this.i18n.language(), {
      dateStyle: 'medium',
      timeStyle: 'short',
    }).format(new Date(value));
  }
}
