import { Directive, DestroyRef, ElementRef, afterNextRender, inject, output } from '@angular/core';

/** Mounted at the end of a dossier list only while another page is available. */
@Directive({ selector: '[dossierScrollEnd]' })
export class DossierScrollEnd {
  readonly dossierScrollEnd = output<void>();

  constructor() {
    const element = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
    const destroy = inject(DestroyRef);
    afterNextRender(() => {
      if (typeof IntersectionObserver === 'undefined') return;
      const observer = new IntersectionObserver((entries) => {
        if (!destroy.destroyed && entries.some((entry) => entry.isIntersecting)) {
          this.dossierScrollEnd.emit();
        }
      }, { rootMargin: '0px 0px 240px 0px' });
      observer.observe(element);
      destroy.onDestroy(() => observer.disconnect());
    });
  }
}
