/**
 * Formats an integer `value` scaled by 10^`scale` (quantity x 10^8, price x 10^10) for `locale`, with no
 * floating point: the integer becomes an exact decimal string, which `Intl.NumberFormat` formats as is.
 * At least `minFraction` and at most `maxFraction` decimals are shown; extra digits are rounded.
 */
export function formatScaled(
  value: bigint | number,
  scale: number,
  locale?: string,
  minFraction = 0,
  maxFraction = scale,
): string {
  const v = BigInt(value)
  const negative = v < 0n
  const padded = (negative ? -v : v).toString().padStart(scale + 1, '0')
  const whole = padded.slice(0, padded.length - scale)
  const fraction = padded.slice(padded.length - scale)
  const format = new Intl.NumberFormat(locale, {
    minimumFractionDigits: minFraction,
    maximumFractionDigits: maxFraction,
  })
  return format.format(
    `${negative ? '-' : ''}${whole}${scale ? `.${fraction}` : ''}` as `${number}`,
  )
}
