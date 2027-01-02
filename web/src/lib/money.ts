import { formatInteger, isExact } from './scaled'

/** The locale for `Intl`: the UI language when it is a real locale (not the pseudo-locale), else the browser's. */
export function intlLocale(language: string): string | undefined {
  try {
    return Intl.NumberFormat.supportedLocalesOf(language)[0] ? language : undefined
  } catch {
    return undefined
  }
}

/**
 * Formats integer minor units (cents) as money in `currency` for `locale`, with no floating point: the cents
 * become an exact decimal string, which `Intl.NumberFormat` formats as is ({@link formatInteger}). `digits` is the currency's minor
 * units in the book (see `MinorUnits` in ./currency), shown in full: `Intl` supplies the symbol and
 * separators, not the scale.
 */
export function formatMoney(
  cents: bigint | number,
  currency: string,
  digits: number,
  locale?: string,
): string {
  const format = new Intl.NumberFormat(locale, {
    style: 'currency',
    currency,
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
  })
  return formatInteger(format, cents, digits)
}

/**
 * Formats a price per unit (x 10^10, major units) as money in `currency`: at least the currency's minor
 * units (`digits`), and up to two decimals more.
 */
export function formatUnitPrice(
  priceE10: bigint | number | string,
  currency: string,
  digits: number,
  locale?: string,
): string {
  const format = new Intl.NumberFormat(locale, {
    style: 'currency',
    currency,
    minimumFractionDigits: digits,
    maximumFractionDigits: digits + 2,
  })
  return formatInteger(format, priceE10, 10)
}

/**
 * The sum of two amounts, exact at any size. One the API client marked as not read exactly (Infinity) is known only
 * to be past the limit: so is the sum with an amount of the same sign, but with one of the other sign it is unknown
 * (NaN, shown as a dash).
 */
export function addCents(a: bigint | number, b: bigint | number): bigint | number {
  if (isExact(a) && isExact(b)) return BigInt(a) + BigInt(b)
  return (a < 0 && b > 0) || (a > 0 && b < 0) ? NaN : Number(a) + Number(b)
}
