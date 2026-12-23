import type { components } from '../api/schema'

type Account = components['schemas']['AccountSummary']

/**
 * What the account lists show for an account: an investment account's whole value, null when it is
 * unknown, or any other account's balance.
 */
export function shownCents(a: Account): number | null {
  return a.kind === 'investment' ? (a.valueCents ?? null) : a.balanceCents
}

/**
 * The accounts less the linked cash that an investment account's value already counts. Cash stays
 * in the list when nothing listed counts it: its investment account is closed and it is not, or is
 * value-only, so worth its own balance alone.
 */
export function withoutCountedCash(accounts: Account[]): Account[] {
  const byUid = new Map(accounts.map((a) => [a.uid, a]))
  return accounts.filter(
    (cash) =>
      !(cash.linkedCashOf ?? []).some((uid) => {
        const investment = byUid.get(uid)
        return investment && !investment.valueOnly && (!investment.closed || cash.closed)
      }),
  )
}
