import { Text } from '@mantine/core'
import type { MinorUnits } from '../lib/currency'
import { formatMoney } from '../lib/money'
import { UNKNOWN } from '../lib/scaled'

/** Shown in place of an amount that could not be worked out. */
export const UNKNOWN_AMOUNT = UNKNOWN

/**
 * An amount of money, or a dash when it is unknown (null). A negative one is red as well as signed,
 * so colour is not the only sign.
 */
export function Amount({
  cents,
  currency,
  units,
  locale,
}: {
  cents: bigint | number | null
  currency: string
  units: MinorUnits
  locale?: string
}) {
  if (cents === null) return <>{UNKNOWN_AMOUNT}</>
  const negative = cents < 0
  return (
    <Text span inherit c={negative ? 'red' : undefined} data-negative={negative || undefined}>
      {formatMoney(cents, currency, units(currency), locale)}
    </Text>
  )
}
