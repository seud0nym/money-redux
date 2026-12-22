import {
  Button,
  Collapse,
  Group,
  List,
  MultiSelect,
  Select,
  Stack,
  Text,
  Title,
} from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { lowPoints } from './forecast'
import { ForecastChart } from './ForecastChart'
import { readForecastChoice, saveForecastChoice } from './forecastChoice'
import { ForecastNotices, ForecastStatus } from './ForecastNotices'
import { useForecastView } from './useForecastView'

const HORIZONS = [30, 90, 365]

/**
 * The forecast of several accounts and their total: pick the accounts, see the total's line and
 * each account's, switch lines on and off from the legend, and read the low points as text. The
 * picker starts from every open account included in forecasts and remembers what the user picks.
 * It stands alone, so any page can place it.
 */
export function AccountsForecast() {
  const { t } = useTranslation()
  const [initial] = useState(readForecastChoice)
  const [stored, setStored] = useState<string[] | null>(initial.choice)
  const [days, setDays] = useState(90)
  const [showByAccount, setShowByAccount] = useState(false)
  const view = useForecastView(stored, days)
  const { locale, open, names, chosen, f, digits, money } = view
  // Until the forecast answers, the picker shows the choice; the default's accounts come with it.
  const value = chosen ?? (f?.accounts ?? []).map((a) => a.accountUid ?? '')
  const [notKept, setNotKept] = useState(initial.failed)

  const pick = (uids: string[]) => {
    setStored(uids)
    setNotKept(!saveForecastChoice(uids))
  }

  const date = dateFormatter(locale)
  const baseCurrency = f?.currency ?? ''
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
      <ForecastStatus view={view} notKept={notKept} />
      {f && (
        <>
          <Text data-testid="forecast-summary">
            {t('bills.forecast.summary', {
              start: money(f.startBalanceCents),
              end: money(f.endBalanceCents),
            })}
          </Text>
          <ForecastNotices forecast={f} names={names} />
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
