/**
 * Formats integer minor units using BigInt integer division and remainder only.
 * Never converts minor units through IEEE-754 floating-point arithmetic.
 */
export function formatMinorUnits(
  amountMinor: number | bigint | string,
  currency = 'USD'
): string {
  let minor: bigint;
  if (typeof amountMinor === 'bigint') {
    minor = amountMinor;
  } else if (typeof amountMinor === 'number') {
    if (!Number.isSafeInteger(amountMinor)) {
      throw new RangeError('amountMinor must be a safe integer');
    }
    minor = BigInt(amountMinor);
  } else if (typeof amountMinor === 'string') {
    const trimmed = amountMinor.trim();
    if (!/^-?\d+$/.test(trimmed)) {
      throw new RangeError('amountMinor string must represent an integer');
    }
    minor = BigInt(trimmed);
  } else {
    throw new RangeError('Unsupported amountMinor value');
  }

  const sign = minor < 0n ? '-' : '';
  const abs = minor < 0n ? -minor : minor;
  const whole = abs / 100n;
  const fraction = (abs % 100n).toString().padStart(2, '0');
  const groupedWhole = whole.toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',');

  return currency ? `${sign}${groupedWhole}.${fraction} ${currency}` : `${sign}${groupedWhole}.${fraction}`;
}

/**
 * Parses a decimal major-unit amount string (e.g. "19.99") directly into integer minor units
 * using string splitting and BigInt integer math without floating-point arithmetic.
 */
export function parseMajorToMinor(input: string): number {
  const trimmed = input.trim();
  const match = /^(\d+)(?:\.(\d{1,2}))?$/.exec(trimmed);
  if (!match) {
    throw new Error('Enter a valid positive amount with up to 2 decimal places.');
  }

  const wholePart = BigInt(match[1]);
  const fracPart = BigInt((match[2] ?? '').padEnd(2, '0'));
  const totalMinor = wholePart * 100n + fracPart;

  if (totalMinor <= 0n) {
    throw new Error('Amount must be greater than zero.');
  }
  if (totalMinor > BigInt(Number.MAX_SAFE_INTEGER)) {
    throw new Error('Amount exceeds maximum supported integer minor units.');
  }
  return Number(totalMinor);
}
