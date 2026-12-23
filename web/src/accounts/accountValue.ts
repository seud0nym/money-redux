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

/**
 * What adding up `listed` counts more than once, by currency: cash linked to several of the
 * investment accounts in it, or listed beside one that counts it too.
 */
export function repeatedCash(listed: Account[], all: Account[]): Map<string, bigint> {
  // An unknown value is not added up, so it counts no cash.
  const counting = new Set(
    listed.filter((a) => a.valueCents != null && !a.valueOnly).map((a) => a.uid),
  )
  const out = new Map<string, bigint>()
  for (const cash of all) {
    const times =
      (cash.linkedCashOf ?? []).filter((uid) => counting.has(uid)).length +
      (listed.includes(cash) ? 1 : 0)
    if (times > 1) {
      const currency = cash.currency ?? ''
      const extra = BigInt(cash.balanceCents) * BigInt(times - 1)
      out.set(currency, (out.get(currency) ?? 0n) + extra)
    }
  }
  return out
}
