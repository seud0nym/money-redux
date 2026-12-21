import type { components } from '../api/schema'

/** One account's line of a forecast. */
export type Forecast = components['schemas']['ForecastAccount']

/** A forecast of a set of accounts: each account's line and their total. */
export type ForecastSet = components['schemas']['Forecast']

/**
 * The days the balance bottoms out on: each day lower than the last different balance before it
 * and lower than the next different balance after it (a flat stretch counts once, on its first
 * day), and the lowest day of all. Balances are compared as integers; days are in date order.
 */
export function lowPoints<D extends { balanceCents: number }>(days: D[]): D[] {
  if (days.length === 0) return []
  // The first day of each run of equal balances.
  const steps = days.filter((d, i) => i === 0 || d.balanceCents !== days[i - 1].balanceCents)
  const out = new Set<D>()
  for (let i = 1; i < steps.length - 1; i++) {
    if (
      steps[i].balanceCents < steps[i - 1].balanceCents &&
      steps[i].balanceCents < steps[i + 1].balanceCents
    ) {
      out.add(steps[i])
    }
  }
  let lowest = steps[0]
  for (const d of steps) if (d.balanceCents < lowest.balanceCents) lowest = d
  // A forecast that never dips has no low point to mark; a flat one has none either.
  if (lowest.balanceCents < steps[0].balanceCents || out.size > 0) out.add(lowest)
  return days.filter((d) => out.has(d))
}

/** `YYYY-MM-DD` of the date `days` after `isoDate`, as a calendar date (no time zone). */
export function addDays(isoDate: string, days: number): string {
  const [y, m, d] = isoDate.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10)
}
