import {
  Alert,
  Button,
  Collapse,
  Group,
  List,
  Loader,
  MultiSelect,
  Select,
  Stack,
  Text,
  Title,
} from '@mantine/core'
import { useCallback, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { useAccounts } from '../accounts/useAccounts'
import { useMinorUnits } from '../api/useCurrencies'
import { dateFormatter, today } from '../lib/date'
import { formatMoney } from '../lib/money'
import { useFormatLocale } from '../settings/FormatSettings'
import { addDays, lowPoints } from './forecast'
import { ForecastChart } from './ForecastChart'
import { readForecastChoice, saveForecastChoice } from './forecastChoice'
import { useForecast } from './useBills'

const HORIZONS = [30, 90, 365]

/**
 * The forecast of several accounts and their total: pick the accounts, see the total's line and
 * each account's, switch lines on and off from the legend, and read the low points as text. The
 * picker starts from every open account included in forecasts and remembers what the user picks.
 * It stands alone, so any page can place it.
 */
export function AccountsForecast() {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const units = useMinorUnits()
  const accounts = useAccounts()
  const [initial] = useState(readForecastChoice)
  const [stored, setStored] = useState<string[] | null>(initial.choice)
  const [days, setDays] = useState(90)
  const [showByAccount, setShowByAccount] = useState(false)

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
  const forecast = useForecast(chosen, addDays(today(), days), accounts.isSuccess)
  // Amounts are shown only once the book's minor units are known: a guessed scale misstates money.
  // No accounts picked shows no forecast, whatever the last one held.
  const f = units.data && !(chosen !== null && chosen.length === 0) ? forecast.data : undefined
  // Until the forecast answers, the picker shows the choice; the default's accounts come with it.
  const value = chosen ?? (f?.accounts ?? []).map((a) => a.accountUid ?? '')
  const lookup = units.data
  const digits = useCallback((currency: string) => (lookup ? lookup(currency) : 0), [lookup])
  const [notKept, setNotKept] = useState(initial.failed)

  const pick = (uids: string[]) => {
    setStored(uids)
    setNotKept(!saveForecastChoice(uids))
  }

  const date = dateFormatter(locale)
  const baseCurrency = f?.currency ?? ''
  const money = (cents: number, currency = baseCurrency) =>
    formatMoney(cents, currency, digits(currency), locale)
  const omitted = (f?.accounts ?? []).filter((a) => !a.inTotal)
  const lows = lowPoints(f?.days ?? [])

  return (
    <Stack gap="xs" component="section" aria-label={t('bills.forecast.title')}>
      <Title order={2} size="h4">
        {t('bills.forecast.title')}
      </Title>
      <Group align="flex-end">
        <MultiSelect
          label={t('bills.forecast.accounts')}
          data={open.map((a) => ({ value: a.uid ?? '', label: a.name ?? '' }))}
          value={value}
          onChange={pick}
          searchable
        />
        <Select
          label={t('bills.forecast.horizon')}
          allowDeselect={false}
          data={HORIZONS.map((d) => ({
            value: String(d),
            label: t('bills.forecast.days', { count: d }),
          }))}
          value={String(days)}
          onChange={(v) => v && setDays(Number(v))}
        />
      </Group>
      {notKept && <Alert color="yellow">{t('bills.forecast.notRemembered')}</Alert>}
      {accounts.isError && <Alert color="red">{t('accounts.failed')}</Alert>}
      {accounts.data && open.length === 0 && <Text c="dimmed">{t('accounts.empty')}</Text>}
      {chosen !== null && chosen.length === 0 && open.length > 0 && (
        <Text c="dimmed">{t('bills.forecast.nonePicked')}</Text>
      )}
      {((forecast.isPending && forecast.fetchStatus !== 'idle') ||
        (forecast.isPlaceholderData && forecast.isFetching) ||
        units.isPending) && <Loader aria-label={t('bills.loading')} />}
      {units.isError && <Alert color="red">{t('bills.failed')}</Alert>}
      {forecast.isError && <Alert color="red">{t('bills.forecast.failed')}</Alert>}
      {f && (
        <>
          <Text data-testid="forecast-summary">
            {t('bills.forecast.summary', {
              start: money(f.startBalanceCents),
              end: money(f.endBalanceCents),
            })}
          </Text>
          {omitted.length > 0 && (
            <List size="sm" c="dimmed" aria-label={t('bills.forecast.omittedAccounts')}>
              {omitted.map((a) => (
                <List.Item key={a.accountUid}>
                  {t('bills.forecast.omittedAccount', {
                    account: names.get(a.accountUid ?? '') ?? '',
                    currency: a.currency ?? '',
                    base: baseCurrency,
                  })}
                </List.Item>
              ))}
            </List>
          )}
          {(f.accounts ?? [])
            .filter((a) => a.omittedTransfers > 0)
            .map((a) => (
              <Text key={a.accountUid} c="dimmed" size="sm">
                {t('bills.forecast.omitted', {
                  count: a.omittedTransfers,
                  account: names.get(a.accountUid ?? '') ?? '',
                })}
              </Text>
            ))}
          {(f.accounts ?? [])
            .filter((a) => a.paymentMissing)
            .map((a) => (
              <Alert key={a.accountUid} color="yellow">
                {t('bills.forecast.paymentMissing', {
                  account: names.get(a.accountUid ?? '') ?? '',
                })}
              </Alert>
            ))}
          <ForecastChart forecast={f} names={names} digits={digits} />
          {lows.length > 0 && (
            <List size="sm" aria-label={t('bills.forecast.lowPoints')}>
              {lows.map((d) => (
                <List.Item key={d.on}>
                  {t('bills.forecast.lowPoint', {
                    date: date(d.on ?? ''),
                    amount: money(d.balanceCents),
                  })}
                </List.Item>
              ))}
            </List>
          )}
          {(f.accounts ?? []).length > 0 && (
            <>
              <Button
                variant="subtle"
                size="compact-sm"
                w="fit-content"
                aria-expanded={showByAccount}
                onClick={() => setShowByAccount((v) => !v)}
              >
                {t(showByAccount ? 'bills.forecast.hideByAccount' : 'bills.forecast.showByAccount')}
              </Button>
              <Collapse expanded={showByAccount}>
                <Stack gap="xs">
                  {(f.accounts ?? []).map((a) => {
                    const accountLows = a.lowPoints ?? []
                    const name = names.get(a.accountUid ?? '') ?? ''
                    return (
                      <div key={a.accountUid}>
                        <Text fw={500} size="sm">
                          {name}
                        </Text>
                        {accountLows.length === 0 ? (
                          <Text size="sm" c="dimmed">
                            {t('bills.forecast.noLowPoints')}
                          </Text>
                        ) : (
                          <List
                            size="sm"
                            aria-label={t('bills.forecast.lowPointsFor', { account: name })}
                          >
                            {accountLows.map((d) => (
                              <List.Item key={d.on}>
                                {t('bills.forecast.lowPoint', {
                                  date: date(d.on ?? ''),
                                  amount: money(d.balanceCents, a.currency ?? baseCurrency),
                                })}
                              </List.Item>
                            ))}
                          </List>
                        )}
                      </div>
                    )
                  })}
                </Stack>
              </Collapse>
            </>
          )}
        </>
      )}
    </Stack>
  )
}
