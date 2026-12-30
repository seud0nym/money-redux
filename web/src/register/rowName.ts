import type { TFunction } from 'i18next'
import { directionOf } from './entryTypes'
import type { RegisterRow } from './useRegister'

/**
 * "Transfer to {account}", for money that goes to another account or, going neither way (a card's
 * payment when nothing is owed), would.
 *
 * @param more whether the transfer is only one of several lines, which is then said
 */
export function transferName(
  t: TFunction,
  account: string,
  amountCents: number,
  more: boolean,
): string {
  const key = directionOf(amountCents) === 'in' ? 'register.transferFrom' : 'register.transferTo'
  const transfer = t(key, { account })
  return more ? t('register.transferAndMore', { transfer }) : transfer
}

/** What stands in for the payee of a transaction without one: its transfer, or nothing. */
export function payeeStandIn(t: TFunction, row: RegisterRow): string {
  if (row.kind === 'valuation') return t('register.valuation')
  const { transfer, splitTransfer } = row
  if (splitTransfer) {
    return transferName(t, splitTransfer.accountName ?? '', splitTransfer.amountCents, true)
  }
  // The cash of an activity is in another account, and the row does not say which way it went.
  if (transfer && row.kind === 'investment' && row.amountCents === 0) {
    return t('register.cashIn', { account: transfer.accountName })
  }
  return transfer ? transferName(t, transfer.accountName ?? '', row.amountCents, false) : ''
}

/** What a transaction is called in plain text: its payee, else what stands in for one. */
export function rowName(t: TFunction, row: RegisterRow): string {
  return row.payeeName || payeeStandIn(t, row)
}
