import { decimalString } from './scaled'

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
 * become an exact decimal string, which `Intl.NumberFormat` formats as is. `digits` is the currency's minor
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
  const value = BigInt(cents)
  const negative = value < 0n
  const padded = (negative ? -value : value).toString().padStart(digits + 1, '0')
  const whole = padded.slice(0, padded.length - digits)
  const fraction = padded.slice(padded.length - digits)
  return format.format(
    `${negative ? '-' : ''}${whole}${digits ? `.${fraction}` : ''}` as `${number}`,
  )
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
  return new Intl.NumberFormat(locale, {
    style: 'currency',
    currency,
    minimumFractionDigits: digits,
    maximumFractionDigits: digits + 2,
  }).format(decimalString(priceE10, 10))
}
