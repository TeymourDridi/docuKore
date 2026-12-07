import { prescriptionJobId } from './prescription-job-id';

describe('temporary prescription job identifier (not a prescription serial)', () => {
  it('encodes creation time and UUID version7 while remaining unique within one millisecond', () => {
    const now = 1796500000123;
    const first = prescriptionJobId(now);
    const second = prescriptionJobId(now);
    expect(first).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    expect(parseInt(first.replaceAll('-', '').slice(0, 12), 16)).toBe(now);
    expect(second).not.toBe(first);
  });
});
