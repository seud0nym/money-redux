/** The locale's decimal and group separators. */
function separators(locale?: string): { decimal: string; group: string } {
  const parts = new Intl.NumberFormat(locale, { useGrouping: true }).formatToParts(12345.6)
  return {
    decimal: parts.find((p) => p.type === 'decimal')?.value ?? '.',
    group: parts.find((p) => p.type === 'group')?.value ?? ',',
  }
}

/** Spaces that locales use, or users type, between groups of digits. */
const SPACES = [' ', ' ', ' ']
const MINUS = /^[-−]/

/** The largest quantity or price the server keeps, a 64-bit integer. */
export const MAX_SCALED = 2n ** 63n - 1n

/**
 * Reads a typed amount as integer minor units, as {@link parseScaled}. Null also when it is too large for a
 * number to hold exactly, which the server refuses too.
 */
export function parseAmount(text: string, digits: number, locale?: string): number | null {
  const value = parseScaled(text, digits, locale)
  const amount = Number(value)
  return value === null || !Number.isSafeInteger(amount) ? null : amount
}

/**
 * Reads typed text as an integer scaled by 10^`digits`, with no floating point: the digits are joined as a
 * string and read as an integer. The locale's decimal separator is the only decimal mark; its group
 * separator (or a space) may group the whole part, with the last group three digits and any other
 * two or three, so a mistyped decimal mark is refused rather than misread. Negative by a leading or
 * trailing minus, or parentheses. Null when blank, not an amount with at most `digits` decimals, or past
 * {@link MAX_SCALED}.
 */
export function parseScaled(text: string, digits: number, locale?: string): bigint | null {
  let s = text.trim()
  let negative = false
  if (s.startsWith('(') && s.endsWith(')')) {
    negative = true
    s = s.slice(1, -1).trim()
  } else if (MINUS.test(s)) {
    negative = true
    s = s.slice(1).trim()
  } else if (s.endsWith('-')) {
    negative = true
    s = s.slice(0, -1).trim()
  } else if (s.startsWith('+')) {
    s = s.slice(1).trim()
  }

  const { decimal, group } = separators(locale)
  const halves = s.split(decimal)
  if (halves.length > 2) return null
  const [whole, fraction = ''] = halves
  if (!/^\d*$/.test(fraction) || fraction.length > digits) return null
  if (halves.length === 2 && digits === 0) return null

  const groupMarks = new Set([group, ...SPACES])
  const groups = [...whole].reduce<string[]>(
    (acc, ch) => {
      if (groupMarks.has(ch)) acc.push('')
      else acc[acc.length - 1] += ch
      return acc
    },
    [''],
  )
  if (!groups.every((g) => /^\d*$/.test(g))) return null
  if (groups.length > 1) {
    const [first, ...rest] = groups
    const last = rest[rest.length - 1]
    const middle = rest.slice(0, -1)
    if (
      first.length === 0 ||
      last.length !== 3 ||
      middle.some((g) => g.length < 2 || g.length > 3)
    ) {
      return null
    }
  }
  const integer = groups.join('')
  if (integer.length === 0 && fraction.length === 0) return null

  const value = BigInt(`${integer || '0'}${fraction.padEnd(digits, '0')}`)
  if (value > MAX_SCALED) return null
  return negative ? -value : value
}

/**
 * Integer minor units as a plain number to edit: no currency symbol and no grouping, exactly
 * `digits` decimals with the locale's decimal separator, negative with a leading "-".
 */
export function formatAmountInput(
  cents: bigint | number | string,
  digits: number,
  locale?: string,
): string {
  const { decimal } = separators(locale)
  const value = BigInt(cents)
  const negative = value < 0n
  const padded = (negative ? -value : value).toString().padStart(digits + 1, '0')
  const whole = padded.slice(0, padded.length - digits)
  const fraction = padded.slice(padded.length - digits)
  return `${negative ? '-' : ''}${whole}${digits ? `${decimal}${fraction}` : ''}`
}

/**
 * A quantity or a price (an integer scaled by 10^`scale`) as a plain number to edit, as {@link
 * formatAmountInput}, but without the zeros at its end beyond `least` decimals.
 */
export function formatFigureInput(
  value: bigint | number | string,
  scale: number,
  least: number,
  locale?: string,
): string {
  const text = formatAmountInput(value, scale, locale)
  if (scale === 0) return text
  const spare = Math.min(scale - least, /0*$/.exec(text)?.[0].length ?? 0)
  const short = text.slice(0, text.length - spare)
  // With no decimals left there is no decimal mark either.
  return spare === scale ? short.slice(0, -separators(locale).decimal.length) : short
}
