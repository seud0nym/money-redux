import { addCents } from '../lib/money'
import type { Portfolio } from './PortfolioFrame'

/** The slices with a place of their own; the rest go into "Other". */
const OWN_SLICES = 6

export interface Holding {
  key: string
  /** Null for the cash. */
  name: string | null
  cents: number
  /** Null if the total is zero or too large. */
  shareE6: number | null
}

export interface AllocationRows {
  /** Slices of their own, largest first. */
  shown: Holding[]
  /** The holdings grouped as "Other", largest first, and what they add up to, exactly. */
  other: Holding[]
  otherCents: bigint | number
  otherShareE6: number | null
}

/** Every security and the cash that the total counts, and that is worth something. */
export function allocationRows(data: Portfolio): AllocationRows {
  const securities: Holding[] = (data.securities ?? [])
    .filter((s) => !s.leftOut)
    .map((s) => ({
      key: s.securityUid ?? '',
      name: s.securityName ?? '',
      cents: s.marketValueCents ?? 0,
      shareE6: s.shareE6 ?? null,
    }))
  const cash: Holding[] = (data.cash ?? [])
    .filter((c) => !c.leftOut)
    .map((c) => ({
      key: `cash:${c.currency}`,
      name: null,
      cents: c.balanceCents ?? 0,
      shareE6: c.shareE6 ?? null,
    }))
  const all = [...securities, ...cash].filter((h) => h.cents > 0).sort((a, b) => b.cents - a.cents)
  const other = all.slice(OWN_SLICES)
  const otherCents = other.reduce<bigint | number>((sum, h) => addCents(sum, h.cents), 0n)
  // Rounded once, half up, from the sum: adding the rounded shares would add their errors.
  const total = addCents(data.totalCents ?? 0, 0n)
  return {
    shown: all.slice(0, OWN_SLICES),
    other,
    otherCents,
    otherShareE6:
      typeof otherCents === 'bigint' && typeof total === 'bigint' && total > 0n
        ? Number((otherCents * 2_000_000n + total) / (2n * total))
        : null,
  }
}
