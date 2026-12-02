import { DatePipe } from '@angular/common';
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  input,
  output,
  signal,
} from '@angular/core';
import { MOCK_TODAY_APPOINTMENTS } from './patient-prototype.data';
import {
  PreparedConsultation,
  PrototypePatient,
  ReviewQueueItem,
  TodayAppointment,
} from './patient-prototype.model';
import { PrototypeIcon } from './prototype-icon';
import { BulkImportDialog, BulkImportResult } from './bulk-import-dialog';
import { SecretaryPreparationDialog } from './secretary-preparation-dialog';

export type PatientSortOption =
  | 'recent_consultation'
  | 'oldest_consultation'
  | 'never_consulted'
  | 'recently_added';

function normalizeText(value: string): string {
  return value
    .normalize('NFD')
    .replace(/[̀-ͯ]/g, '')
    .toLowerCase();
}

@Component({
  selector: 'app-patient-directory',
  imports: [
    DatePipe,
    PrototypeIcon,
    BulkImportDialog,
    SecretaryPreparationDialog,
  ],
  templateUrl: './patient-directory.html',
  styleUrl: './patient-directory.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PatientDirectory {
  readonly patients = input.required<readonly PrototypePatient[]>();
  readonly previewDate = input<string>('Dimanche 22 novembre 2026');
  readonly todayAppointments = input<readonly TodayAppointment[]>(
    MOCK_TODAY_APPOINTMENTS
  );
  readonly preparedConsultations = input<readonly PreparedConsultation[]>([]);
  readonly reviewQueue = input<readonly ReviewQueueItem[]>([]);

  readonly addPatient = output<void>();
  readonly openPatient = output<PrototypePatient>();
  readonly notify = output<string>();
  readonly batchImported = output<BulkImportResult>();
  readonly preparationSaved = output<PreparedConsultation>();

  readonly search = signal('');
  readonly sortOption = signal<PatientSortOption>('recent_consultation');

  // Modals state
  readonly bulkImportOpen = signal(false);
  readonly prepDialogOpen = signal(false);

  readonly filteredPatients = computed(() => {
    const query = normalizeText(this.search().trim());
    const sort = this.sortOption();

    const matched = this.patients().filter((patient) => {
      if (!query) return true;
      const firstName = normalizeText(patient.firstName);
      const familyName = normalizeText(patient.familyName);
      const fullName = `${firstName} ${familyName}`;
      const reverseName = `${familyName} ${firstName}`;
      const rawPhone = patient.phone.replace(/\D/g, '');
      const queryDigits = query.replace(/\D/g, '');

      return (
        fullName.includes(query) ||
        reverseName.includes(query) ||
        (queryDigits.length >= 3 && rawPhone.includes(queryDigits))
      );
    });

    return [...matched].sort((a, b) => {
      switch (sort) {
        case 'recent_consultation': {
          if (!a.lastConsultation && !b.lastConsultation) return 0;
          if (!a.lastConsultation) return 1;
          if (!b.lastConsultation) return -1;
          return b.lastConsultation.localeCompare(a.lastConsultation);
        }
        case 'oldest_consultation': {
          if (!a.lastConsultation && !b.lastConsultation) return 0;
          if (!a.lastConsultation) return 1;
          if (!b.lastConsultation) return -1;
          return a.lastConsultation.localeCompare(b.lastConsultation);
        }
        case 'never_consulted': {
          const aHas = a.consultations.length > 0;
          const bHas = b.consultations.length > 0;
          if (!aHas && bHas) return -1;
          if (aHas && !bHas) return 1;
          return a.familyName.localeCompare(b.familyName);
        }
        case 'recently_added': {
          const aCreated = a.createdAt || '2026-01-01';
          const bCreated = b.createdAt || '2026-01-01';
          return bCreated.localeCompare(aCreated);
        }
      }
    });
  });

  protected onSearchInput(event: Event): void {
    this.search.set((event.target as HTMLInputElement).value);
  }

  protected onSortChange(event: Event): void {
    this.sortOption.set(
      (event.target as HTMLSelectElement).value as PatientSortOption
    );
  }

  protected resetFilters(): void {
    this.search.set('');
    this.sortOption.set('recent_consultation');
  }

  protected openTodayPatient(appointment: TodayAppointment): void {
    const found = this.patients().find((p) => p.id === appointment.patientId);
    if (found) {
      this.openPatient.emit(found);
    } else {
      this.notify.emit(`Dossier introuvable pour ${appointment.patientName}`);
    }
  }

  protected openPatientForPreparation(prep: PreparedConsultation): void {
    const found = this.patients().find((p) => p.id === prep.patientId);
    if (found) {
      this.openPatient.emit(found);
    } else {
      this.notify.emit(`Dossier introuvable pour ${prep.patientName}`);
    }
  }

  protected calculateAge(dobString: string): number | null {
    if (!dobString) return null;
    const dob = new Date(dobString);
    if (isNaN(dob.getTime())) return null;
    const now = new Date(2026, 10, 22);
    let age = now.getFullYear() - dob.getFullYear();
    const monthDiff = now.getMonth() - dob.getMonth();
    if (monthDiff < 0 || (monthDiff === 0 && now.getDate() < dob.getDate())) {
      age--;
    }
    return age;
  }

  protected openBulkImportModal(): void {
    this.bulkImportOpen.set(true);
  }

  protected handleBulkImport(result: BulkImportResult): void {
    this.batchImported.emit(result);
  }

  protected openPreparationModal(): void {
    this.prepDialogOpen.set(true);
  }

  protected handlePreparationSaved(prep: PreparedConsultation): void {
    this.preparationSaved.emit(prep);
  }
}
