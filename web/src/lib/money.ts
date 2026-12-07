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
 * become an exact decimal string, which `Intl.NumberFormat` formats as is.
 */
export function formatMoney(cents: bigint | number, currency: string, locale?: string): string {
  const format = new Intl.NumberFormat(locale, { style: 'currency', currency })
  const digits = format.resolvedOptions().maximumFractionDigits ?? 2
  const value = BigInt(cents)
  const negative = value < 0n
  const padded = (negative ? -value : value).toString().padStart(digits + 1, '0')
  const whole = padded.slice(0, padded.length - digits)
  const fraction = padded.slice(padded.length - digits)
  return format.format(
    `${negative ? '-' : ''}${whole}${digits ? `.${fraction}` : ''}` as `${number}`,
  )
}
