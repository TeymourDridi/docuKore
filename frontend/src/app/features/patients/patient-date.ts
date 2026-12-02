export function patientDateFormatter(language: string): Intl.DateTimeFormat {
  // A patient date-only value must retain its calendar day in every viewer's timezone.
  return new Intl.DateTimeFormat(language, {
    dateStyle: 'long',
    calendar: 'gregory',
    timeZone: 'UTC',
  });
}
