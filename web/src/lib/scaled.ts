/**
 * Formats an integer `value` scaled by 10^`scale` (quantity x 10^8, price x 10^10) for `locale`, with no
 * floating point: the integer becomes an exact decimal string, which `Intl.NumberFormat` formats as is.
 * The API sends a quantity or price as a string of digits, which may be past what a number holds exactly.
 * At least `minFraction` and at most `maxFraction` decimals are shown; extra digits are rounded.
 */
export function formatScaled(
  value: bigint | number | string,
  scale: number,
  locale?: string,
  minFraction = 0,
  maxFraction = scale,
): string {
  const format = new Intl.NumberFormat(locale, {
    minimumFractionDigits: minFraction,
    maximumFractionDigits: maxFraction,
  })
  return formatInteger(format, value, scale)
}

/** Shown in place of a figure that could not be worked out. */
export const UNKNOWN = '\u2014'

/** Whether an integer is exactly what it was: a number past 2^53 - 1 may have lost digits. */
export function isExact(value: bigint | number | string): boolean {
  return typeof value !== 'number' || Number.isSafeInteger(value)
}

/** Whether an integer is known to be past 2^53 - 1, either sign, the largest amount the server takes. */
export function isPastLimit(value: bigint | number): boolean {
  return value > Number.MAX_SAFE_INTEGER || value < -Number.MAX_SAFE_INTEGER
}

/**
 * An integer scaled by 10^`scale`, formatted exactly by `format`. A number past what is exact, such as an amount
 * the API client marked, is only said to be more than the limit, or less for a negative one.
 */
export function formatInteger(
  format: { format: (value: `${number}`) => string },
  value: bigint | number | string,
  scale: number,
): string {
  if (Number.isNaN(value)) return UNKNOWN
  if (typeof value !== 'number' || !isPastLimit(value)) {
    return format.format(decimalString(value, scale))
  }
  const limit = value > 0 ? Number.MAX_SAFE_INTEGER : -Number.MAX_SAFE_INTEGER
  return `${value > 0 ? '>' : '<'}${format.format(decimalString(limit, scale))}`
}

/** An integer scaled by 10^`scale` as an exact decimal string, which `Intl.NumberFormat` takes as is. */
export function decimalString(value: bigint | number | string, scale: number): `${number}` {
  const v = BigInt(value)
  const negative = v < 0n
  const padded = (negative ? -v : v).toString().padStart(scale + 1, '0')
  const whole = padded.slice(0, padded.length - scale)
  const fraction = padded.slice(padded.length - scale)
  return `${negative ? '-' : ''}${whole}${scale ? `.${fraction}` : ''}` as `${number}`
}

/** Formats a ratio x 10^6 as a percentage for `locale`: at most one decimal, or exactly `digits`. */
export function formatPercentE6(
  ratioE6: bigint | number,
  locale?: string,
  digits?: number,
): string {
  const format = new Intl.NumberFormat(locale, {
    style: 'percent',
    minimumFractionDigits: digits ?? 0,
    maximumFractionDigits: digits ?? 1,
  })
  return formatInteger(format, ratioE6, 6)
}
