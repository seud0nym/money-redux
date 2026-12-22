import { Text } from '@mantine/core'
import type { MinorUnits } from '../lib/currency'
import { formatMoney } from '../lib/money'

/** An amount of money. A negative one is red as well as signed, so colour is not the only sign. */
export function Amount({
  cents,
  currency,
  units,
  locale,
}: {
  cents: bigint | number
  currency: string
  units: MinorUnits
  locale?: string
}) {
  const negative = BigInt(cents) < 0n
  return (
    <Text span inherit c={negative ? 'red' : undefined} data-negative={negative || undefined}>
      {formatMoney(cents, currency, units(currency), locale)}
    </Text>
  )
}
