import type { components } from '../api/schema'

type Account = components['schemas']['AccountSummary']

/** A ledger that holds cash of an investment account. */
export interface CashLedger {
  /** The account whose ledger it is: a linked cash account, or the investment account itself. */
  account: Account
  own: boolean
  /** Whether a new transaction can be entered in it. */
  newEntries: boolean
}

/** The cash accounts linked to an investment account, in list order. */
export function linkedCash(investment: Account, all: Account[]): Account[] {
  return all.filter((a) => (a.linkedCashOf ?? []).includes(investment.uid ?? ''))
}

/**
 * The ledgers that hold an investment account's cash, the one to open first. While it has an open
 * linked cash account its cash belongs there, so its own ledger is listed only for the cash
 * already in it (`ownEntries`), and takes no new transactions.
 */
export function cashLedgers(
  investment: Account,
  all: Account[],
  ownEntries: boolean,
): CashLedger[] {
  const linked = linkedCash(investment, all).map((account) => ({
    account,
    own: false,
    newEntries: true,
  }))
  const open = linked.filter((l) => !l.account.closed)
  const closed = linked.filter((l) => l.account.closed)
  const listed = ownEntries || linked.length === 0 || (open.length === 0 && !investment.closed)
  const own = listed ? [{ account: investment, own: true, newEntries: open.length === 0 }] : []
  return investment.closed ? [...open, ...closed, ...own] : [...open, ...own, ...closed]
}

/**
 * The accounts that the cash of an investment transaction can come from or go to: open ones in the
 * same currency, and the investment account itself while no open cash account is linked to it.
 *
 * @param current where it is now, which is always one of them
 */
export function cashChoices(investment: Account, all: Account[], current?: string): Account[] {
  const linked = linkedCash(investment, all).some((a) => !a.closed)
  return all.filter(
    (a) =>
      a.uid === current ||
      (a.uid === investment.uid
        ? !linked
        : !a.closed &&
          !a.valueOnly &&
          a.kind !== 'investment' &&
          a.currency === investment.currency),
  )
}

/**
 * Where the cash of a new investment transaction starts: the linked cash account that the Cash view
 * opens at, or the investment account itself. Empty if the linked one is in another currency, as
 * the user must then choose.
 */
export function startingCash(investment: Account, all: Account[]): string {
  const [cash = investment] = linkedCash(investment, all).filter((a) => !a.closed)
  return cash.currency === investment.currency ? (cash.uid ?? '') : ''
}
