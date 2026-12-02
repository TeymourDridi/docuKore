const LOCAL_DATE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/;

export function formatLocalDateTime(date: Date): string {
  const year = String(date.getFullYear()).padStart(4, '0');
  const day = `${year}-${padTwo(date.getMonth() + 1)}-${padTwo(date.getDate())}`;
  const time = `${padTwo(date.getHours())}:${padTwo(date.getMinutes())}`;
  return `${day}T${time}`;
}

export function parseLocalDateTime(value: string): Date | null {
  if (value.length !== 16 || !LOCAL_DATE_TIME.test(value) || value.startsWith('0000')) {
    return null;
  }

  // An ISO date-time without an offset is local. This preserves years 0001–0099
  // and uses Date's compatible disambiguation (the earlier instant in a repeated hour).
  const date = new Date(value);
  // Reject invalid dates, calendar rollovers and local times shifted out of DST gaps.
  return formatLocalDateTime(date) === value ? date : null;
}

export function toOffsetDateTime(date: Date): string {
  const offsetMinutes = -date.getTimezoneOffset();
  const sign = offsetMinutes < 0 ? '-' : '+';
  const absoluteMinutes = Math.abs(offsetMinutes);
  const hours = padTwo(Math.floor(absoluteMinutes / 60));
  const minutes = padTwo(absoluteMinutes % 60);
  return `${formatLocalDateTime(date)}:00${sign}${hours}:${minutes}`;
}

function padTwo(value: number): string {
  return String(value).padStart(2, '0');
}
