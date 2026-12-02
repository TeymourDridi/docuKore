import {
  formatLocalDateTime,
  parseLocalDateTime,
  toOffsetDateTime,
} from './consultation-date-time';

const inNewYork = Intl.DateTimeFormat().resolvedOptions().timeZone === 'America/New_York';

describe('consultation date-time', () => {
  it('formats local components with zero padding and drops seconds without rounding', () => {
    const date = new Date(2026, 1, 3, 4, 5, 59, 999);

    expect(formatLocalDateTime(date)).toBe('2026-02-03T04:05');
  });

  it.each([
    '',
    '2026-02-03',
    '2026-2-03T04:05',
    '2026-02-03T4:05',
    '2026-02-03 04:05',
    '2026-02-03T04:05:00',
    '2026-02-03T04:05Z',
    '2026-02-03T04:05+01:00',
    ' 2026-02-03T04:05',
    '2026-02-03T04:05\n',
    '0000-02-03T04:05',
    '10000-02-03T04:05',
    '2026-00-03T04:05',
    '2026-13-03T04:05',
    '2026-02-00T04:05',
    '2026-02-29T04:05',
    '2026-04-31T04:05',
    '2026-02-03T24:00',
    '2026-02-03T04:60',
  ])('rejects missing, malformed or out-of-range input %j', (value) => {
    expect(parseLocalDateTime(value)).toBeNull();
  });

  it('parses a valid leap day at the selected minute in the local zone', () => {
    expect(parseLocalDateTime('2024-02-29T09:05')).toEqual(new Date(2024, 1, 29, 9, 5));
  });

  it.each<[string, number]>([
    ['0001-02-03T04:05', 1],
    ['0004-02-29T04:05', 4],
    ['0099-02-03T04:05', 99],
  ])('preserves early year %s without shifting into the 1900s', (input, year) => {
    const date = parseLocalDateTime(input)!;

    expect(date.getFullYear()).toBe(year);
    expect(formatLocalDateTime(date)).toBe(input);
  });

  it.each(['2001-01-15T12:34', '2099-07-15T12:34'])(
    'serializes %s as the same instant with its local wall clock and explicit offset',
    (input) => {
      const date = parseLocalDateTime(input)!;
      const result = toOffsetDateTime(date);
      const offset = date.getTimezoneOffset();

      expect(result.startsWith(`${input}:00${offset > 0 ? '-' : '+'}`)).toBe(true);
      expect(result).toMatch(/[+-]\d{2}:\d{2}$/);
      if (offset === 0) {
        expect(result).toBe(`${input}:00+00:00`);
      }
      expect(Date.parse(result)).toBe(date.getTime());
    }
  );

  it.skipIf(!inNewYork)('uses the selected date’s offset in both summer and winter', () => {
    expect(toOffsetDateTime(new Date(2026, 0, 15, 12, 34, 56))).toBe('2026-01-15T12:34:00-05:00');
    expect(toOffsetDateTime(new Date(2026, 6, 15, 12, 34, 56))).toBe('2026-07-15T12:34:00-04:00');
  });

  it.skipIf(!inNewYork)('rejects a local time in the spring-forward gap', () => {
    expect(parseLocalDateTime('2026-03-08T02:30')).toBeNull();
  });

  it.skipIf(!inNewYork)('chooses the earlier instant in the repeated fall-back hour', () => {
    expect(parseLocalDateTime('2026-11-01T01:30')).toEqual(new Date('2026-11-01T05:30:00Z'));
  });
});
