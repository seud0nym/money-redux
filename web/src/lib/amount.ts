/** The currency's minor-unit digits, as `Intl` knows them (USD 2, JPY 0, BHD 3). */
export function fractionDigits(currency: string, locale?: string): number {
  const format = new Intl.NumberFormat(locale, { style: 'currency', currency })
  return format.resolvedOptions().maximumFractionDigits ?? 2
}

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

/**
 * Reads a typed amount as integer minor units, with no floating point: the digits are joined as a
 * string and read as an integer. The locale's decimal separator is the only decimal mark; its group
 * separator (or a space) may group the whole part, with the last group three digits and any other
 * two or three, so a mistyped decimal mark is refused rather than misread. Negative by a leading or
 * trailing minus, or parentheses. Null when blank or not an amount with at most `digits` decimals.
 */
export function parseAmount(text: string, digits: number, locale?: string): number | null {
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
  if (value > BigInt(Number.MAX_SAFE_INTEGER)) return null
  const cents = Number(value)
  return negative && cents !== 0 ? -cents : cents
}

/**
 * Integer minor units as a plain number to edit: no currency symbol and no grouping, exactly
 * `digits` decimals with the locale's decimal separator, negative with a leading "-".
 */
export function formatAmountInput(cents: number, digits: number, locale?: string): string {
  const { decimal } = separators(locale)
  const value = BigInt(cents)
  const negative = value < 0n
  const padded = (negative ? -value : value).toString().padStart(digits + 1, '0')
  const whole = padded.slice(0, padded.length - digits)
  const fraction = padded.slice(padded.length - digits)
  return `${negative ? '-' : ''}${whole}${digits ? `${decimal}${fraction}` : ''}`
}
