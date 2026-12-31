import { describe, expect, it } from 'vitest';
import { formatMinorUnits, parseMajorToMinor } from '../utils/money';

describe('money integer minor-unit utilities', () => {
  it('formats zero, small cents, negatives, and huge 64-bit amounts without floating point', () => {
    expect(formatMinorUnits(0, 'USD')).toBe('0.00 USD');
    expect(formatMinorUnits(5, 'USD')).toBe('0.05 USD');
    expect(formatMinorUnits(-5, 'USD')).toBe('-0.05 USD');
    expect(formatMinorUnits(1999, 'USD')).toBe('19.99 USD');
    expect(formatMinorUnits(-700000, 'USD')).toBe('-7,000.00 USD');
    expect(formatMinorUnits('9007199254740999', 'USD')).toBe('90,071,992,547,409.99 USD');
    expect(formatMinorUnits(123456789012345n, 'USD')).toBe('1,234,567,890,123.45 USD');
  });

  it('rejects non-integer minor inputs', () => {
    expect(() => formatMinorUnits(10.99, 'USD')).toThrow();
    expect(() => formatMinorUnits('10.99', 'USD')).toThrow();
  });

  it('parses decimal major-unit strings into exact integer minor units', () => {
    expect(parseMajorToMinor('19.99')).toBe(1999);
    expect(parseMajorToMinor('0.01')).toBe(1);
    expect(parseMajorToMinor('10.5')).toBe(1050);
    expect(parseMajorToMinor('5000')).toBe(500000);
    expect(parseMajorToMinor('  42.09 ')).toBe(4209);
  });

  it('rejects zero, negative, float precision >2 decimals, and scientific notation inputs', () => {
    expect(() => parseMajorToMinor('0')).toThrow();
    expect(() => parseMajorToMinor('0.00')).toThrow();
    expect(() => parseMajorToMinor('-10.00')).toThrow();
    expect(() => parseMajorToMinor('10.999')).toThrow();
    expect(() => parseMajorToMinor('1e2')).toThrow();
    expect(() => parseMajorToMinor('abc')).toThrow();
  });
});
