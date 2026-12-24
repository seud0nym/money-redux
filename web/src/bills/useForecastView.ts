import { useCallback, useMemo } from 'react'
import { useAccounts } from '../accounts/useAccounts'
import { useMinorUnits } from '../api/useCurrencies'
import { today } from '../lib/date'
import { formatMoney } from '../lib/money'
import { useFormatLocale } from '../settings/FormatSettings'
import { addDays } from './forecast'
import { useForecast } from './useBills'
import type { ForecastChoice } from './useForecastChoice'

/**
 * What every view of the forecast needs: the accounts, the choice less any that have closed, the
 * forecast for the next `days`, and how to name and format what is in it.
 */
export function useForecastView(choice: ForecastChoice, days: number) {
  const stored = choice.uids
  const locale = useFormatLocale()
  const units = useMinorUnits()
  const accounts = useAccounts()

  const open = useMemo(
    () => (accounts.data?.accounts ?? []).filter((a) => !a.closed),
    [accounts.data],
  )
  const names = useMemo(
    () => new Map((accounts.data?.accounts ?? []).map((a) => [a.uid ?? '', a.name ?? ''])),
    [accounts.data],
  )
  // A remembered account that has since closed or gone is dropped from the choice.
  const openUids = useMemo(() => new Set(open.map((a) => a.uid ?? '')), [open])
  const chosen = useMemo(
    () => (stored === null || !accounts.data ? stored : stored.filter((u) => openUids.has(u))),
    [stored, accounts.data, openUids],
  )
  const forecast = useForecast(
    chosen,
    addDays(today(), days),
    accounts.isSuccess && !choice.pending,
  )
  // Amounts are shown only once the book's minor units are known: a guessed scale misstates money.
  // No accounts picked shows no forecast, whatever the last one held.
  const f = units.data && !(chosen !== null && chosen.length === 0) ? forecast.data : undefined
  const lookup = units.data
  const digits = useCallback((currency: string) => (lookup ? lookup(currency) : 0), [lookup])
  const money = (cents: number, currency = f?.currency ?? '') =>
    formatMoney(cents, currency, digits(currency), locale)

  return { choice, locale, units, accounts, open, names, chosen, forecast, f, digits, money }
}

export type ForecastView = ReturnType<typeof useForecastView>
