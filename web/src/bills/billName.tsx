import { Text } from '@mantine/core'
import type { TFunction } from 'i18next'
import { useTranslation } from 'react-i18next'
import type { Bill } from './useBills'

/** "Transfer to {account}" for the bill's first transfer line, saying when there is more. */
function transferText(t: TFunction, bill: Bill): string | undefined {
  const lines = bill.lines ?? []
  const line = lines.find((l) => l.transferAccountName)
  if (!line) return undefined
  // A card payment can be nothing when nothing is owed: it still goes to the card.
  const key = line.amountCents > 0 ? 'register.transferFrom' : 'register.transferTo'
  const transfer = t(key, { account: line.transferAccountName })
  return lines.length > 1 ? t('bills.transferAndMore', { transfer }) : transfer
}

/** What a bill is called in plain text: its payee, else its transfer, else that it has none. */
export function billName(t: TFunction, bill: Bill): string {
  return bill.payeeName || transferText(t, bill) || t('bills.noPayee')
}

/**
 * A bill's name on screen. A payee has its transfer in smaller text below; anything standing in for
 * a payee is set apart in style.
 */
export function BillName({ bill }: { bill: Bill }) {
  const { t } = useTranslation()
  if (!bill.payeeName) {
    return (
      <Text span inherit fs="italic" c="dimmed">
        {billName(t, bill)}
      </Text>
    )
  }
  const transfer = transferText(t, bill)
  return (
    <>
      {bill.payeeName}
      {transfer && (
        <Text span display="block" size="xs" c="dimmed">
          {transfer}
        </Text>
      )}
    </>
  )
}
