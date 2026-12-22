import type { components } from '../api/schema'

export type Category = components['schemas']['SpendingCategory']

/** The named categories with a bar of their own; the rest go into "Other". */
const NAMED_BARS = 8

export interface SpendingRows {
  /** Bars of their own, largest first. */
  shown: Category[]
  /** The categories grouped as "Other", largest first, and what they add up to. */
  other: Category[]
  otherCents: number
  /** Categories whose refunds exceed their spending. */
  refunds: Category[]
  /** The spending that has bars, which shares are of. */
  totalCents: number
  /** The largest bar, which the others are drawn against. */
  largestCents: number
}

const sum = (rows: Category[]) => rows.reduce((total, c) => total + (c.spentCents ?? 0), 0)

/** Uncategorised spending keeps its own bar, and does not count among the named ones. */
export function spendingRows(categories: Category[]): SpendingRows {
  const spent = categories
    .filter((c) => (c.spentCents ?? 0) > 0)
    .sort((a, b) => (b.spentCents ?? 0) - (a.spentCents ?? 0))
  const other = spent.filter((c) => c.uid).slice(NAMED_BARS)
  const shown = spent.filter((c) => !other.includes(c))
  const otherCents = sum(other)
  return {
    shown,
    other,
    otherCents,
    refunds: categories.filter((c) => (c.spentCents ?? 0) < 0),
    totalCents: sum(spent),
    largestCents: Math.max(otherCents, ...shown.map((c) => c.spentCents ?? 0)),
  }
}
