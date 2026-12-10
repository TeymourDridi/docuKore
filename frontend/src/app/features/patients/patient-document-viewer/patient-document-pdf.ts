import { Component, input, output } from '@angular/core';
import { NgxExtendedPdfViewerModule, pdfDefaultOptions } from 'ngx-extended-pdf-viewer';

/** Loaded only when a PDF is opened; all engine resources stay on this installation. */
@Component({
  selector: 'app-patient-document-pdf',
  imports: [NgxExtendedPdfViewerModule],
  template: `<div (click)="blockNavigation($event)">
    <ngx-extended-pdf-viewer
      [src]="source()"
      height="65vh"
      [language]="language()"
      [authorization]="true"
      [showOpenFileButton]="false"
      [enableDragAndDrop]="false"
      [supportsDownloading]="false"
      [showDownloadButton]="false"
      [enablePrint]="false"
      [showPrintButton]="false"
      [showSecondaryToolbarButton]="false"
      [showSidebarButton]="false"
      [showPresentationModeButton]="false"
      [showEditorButtons]="false"
      [disableEditorButtons]="true"
      [disableForms]="true"
      [showFreeFloatingBar]="false"
      [ignoreKeyboard]="true"
      [contextMenuAllowed]="false"
      [listenToURL]="false"
      [logLevel]="0"
      [zoom]="'page-width'"
      (pdfLoaded)="loaded.emit()"
      (pdfLoadingFailed)="failed.emit()"
    />
  </div>`,
})
export class PatientDocumentPdf {
  readonly source = input.required<string>();
  readonly language = input.required<string>();
  readonly loaded = output<void>();
  readonly failed = output<void>();
  constructor() {
    pdfDefaultOptions.assetsFolder = '/assets/pdf-viewer';
    pdfDefaultOptions.annotationMode = 0; // No PDF actions, links, embedded attachments or interactive forms.
    pdfDefaultOptions.annotationEditorMode = -1;
    pdfDefaultOptions.enableScripting = false;
    pdfDefaultOptions.enableCatalogAAJavaScript = false;
    pdfDefaultOptions.enableOpenActionJavaScript = false;
    pdfDefaultOptions.enableXfa = false;
    pdfDefaultOptions.enableAutoLinking = false;
    pdfDefaultOptions.disableHistory = true;
    pdfDefaultOptions.historyUpdateUrl = false;
    pdfDefaultOptions.disableAutoFetch = true;
    pdfDefaultOptions.disableStream = true;
    pdfDefaultOptions.disableRange = false;
  }
  protected blockNavigation(event: Event): void {
    if (event.target instanceof Element && event.target.closest('a')) event.preventDefault();
  }
}
