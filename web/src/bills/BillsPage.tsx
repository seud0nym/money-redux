import {
  Alert,
  Badge,
  Button,
  Group,
  List,
  Loader,
  Select,
  Stack,
  Table,
  Text,
  Title,
} from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { useAccounts } from '../accounts/useAccounts'
import { errorText } from '../api/errors'
import { addDays, lowPoints, type Forecast } from './forecast'
import { dateFormatter, today } from '../lib/date'
import { useMinorUnits } from '../api/useCurrencies'
import type { MinorUnits } from '../lib/currency'
import { formatMoney } from '../lib/money'
import { useFormatLocale } from '../settings/FormatSettings'
import { ForecastChart } from './ForecastChart'
import { useAdvanceBill, useBills, useForecast, type Bill } from './useBills'

const HORIZONS = [30, 90, 365]

function BillRow({
  bill,
  units,
  locale,
  onEnter,
  onSkip,
  busy,
}: {
  bill: Bill
  units: MinorUnits
  locale?: string
  onEnter: (b: Bill) => void
  onSkip: (b: Bill) => void
  busy: boolean
}) {
  const { t } = useTranslation()
  const format = dateFormatter(locale)
  const date = (iso?: string) => (iso ? format(iso) : '')
  const canEnter = bill.accountUid != null && bill.linesMatch
  return (
    <Table.Tr data-testid="bill">
      <Table.Td>
        {date(bill.dueOn)}
        {bill.overdue && (
          <Badge color="red" variant="light" ml="xs">
            {t('bills.overdue')}
          </Badge>
        )}
      </Table.Td>
      <Table.Td>{bill.payeeName}</Table.Td>
      <Table.Td>{bill.accountName ?? t('bills.noAccount')}</Table.Td>
      <Table.Td ta="right">
        {bill.currency
          ? formatMoney(bill.amountCents, bill.currency, units(bill.currency), locale)
          : null}
      </Table.Td>
      <Table.Td>
        <Group gap="xs" wrap="nowrap" justify="flex-end">
          <Button
            size="xs"
            disabled={!canEnter || busy}
            title={
              canEnter ? undefined : t(bill.accountUid ? 'bills.splitsMismatch' : 'bills.noAccount')
            }
            aria-label={t('bills.enterFor', {
              payee: bill.payeeName ?? '',
              date: date(bill.dueOn),
            })}
            onClick={() => onEnter(bill)}
          >
            {t('bills.enter')}
          </Button>
          <Button
            size="xs"
            variant="default"
            disabled={busy}
            aria-label={t('bills.skipFor', { payee: bill.payeeName ?? '', date: date(bill.dueOn) })}
            onClick={() => onSkip(bill)}
          >
            {t('bills.skip')}
          </Button>
        </Group>
      </Table.Td>
    </Table.Tr>
  )
}

function BillsSection({ units, locale }: { units: MinorUnits; locale?: string }) {
  const { t } = useTranslation()
  const bills = useBills()
  const enter = useAdvanceBill('enter')
  const skip = useAdvanceBill('skip')
  const failure = enter.error ?? skip.error
  const busy = enter.isPending || skip.isPending
  const run = (m: typeof enter) => (b: Bill) => {
    enter.reset()
    skip.reset()
    m.mutate(b)
  }

  return (
    <Stack gap="xs" component="section" aria-label={t('bills.upcoming')}>
      <Title order={2} size="h4">
        {t('bills.upcoming')}
      </Title>
      {failure && (
        <Alert color="red" role="alert">
          {errorText(t, failure)}
        </Alert>
      )}
      {bills.isPending && <Loader aria-label={t('bills.loading')} />}
      {bills.isError && <Alert color="red">{t('bills.failed')}</Alert>}
      {bills.data && bills.data.length === 0 && <Text c="dimmed">{t('bills.empty')}</Text>}
      {bills.data && bills.data.length > 0 && (
        <Table>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t('bills.due')}</Table.Th>
              <Table.Th>{t('bills.payee')}</Table.Th>
              <Table.Th>{t('bills.account')}</Table.Th>
              <Table.Th ta="right">{t('bills.amount')}</Table.Th>
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {bills.data.map((b) => (
              <BillRow
                key={`${b.scheduleUid}:${b.occurrenceOn}`}
                bill={b}
                units={units}
                locale={locale}
                busy={busy}
                onEnter={run(enter)}
                onSkip={run(skip)}
              />
            ))}
          </Table.Tbody>
        </Table>
      )}
    </Stack>
  )
}

/** The chart's low points as text: the chart shows them only on hover. */
function LowPoints({
  forecast,
  digits,
  locale,
}: {
  forecast: Forecast
  digits: number
  locale?: string
}) {
  const { t } = useTranslation()
  const date = dateFormatter(locale)
  const lows = lowPoints(forecast.days ?? [])
  if (lows.length === 0) return null
  return (
    <List size="sm" aria-label={t('bills.forecast.lowPoints')}>
      {lows.map((d) => (
        <List.Item key={d.on}>
          {t('bills.forecast.lowPoint', {
            date: date(d.on ?? ''),
            amount: formatMoney(d.balanceCents, forecast.currency ?? '', digits, locale),
          })}
        </List.Item>
      ))}
    </List>
  )
}

function ForecastSection({ units, locale }: { units: MinorUnits; locale?: string }) {
  const { t } = useTranslation()
  const accounts = useAccounts()
  const [picked, setPicked] = useState<string | null>(null)
  const [days, setDays] = useState(90)
  const open = (accounts.data?.accounts ?? []).filter((a) => !a.closed)
  const accountUid = picked ?? open[0]?.uid ?? null
  const account = open.find((a) => a.uid === accountUid)
  const forecast = useForecast(accountUid, addDays(today(), days))
  const f = forecast.data
  const digits = f ? units(f.currency ?? '') : 0

  return (
    <Stack gap="xs" component="section" aria-label={t('bills.forecast.title')}>
      <Title order={2} size="h4">
        {t('bills.forecast.title')}
      </Title>
      <Group>
        <Select
          label={t('bills.forecast.account')}
          allowDeselect={false}
          data={open.map((a) => ({ value: a.uid ?? '', label: a.name ?? '' }))}
          value={accountUid}
          onChange={setPicked}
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
      {accounts.isError && <Alert color="red">{t('accounts.failed')}</Alert>}
      {accounts.data && open.length === 0 && <Text c="dimmed">{t('accounts.empty')}</Text>}
      {forecast.isPending && accountUid !== null && <Loader aria-label={t('bills.loading')} />}
      {forecast.isError && <Alert color="red">{t('bills.forecast.failed')}</Alert>}
      {f && (
        <>
          <Text data-testid="forecast-summary">
            {t('bills.forecast.summary', {
              start: formatMoney(f.startBalanceCents, f.currency ?? '', digits, locale),
              end: formatMoney(f.endBalanceCents, f.currency ?? '', digits, locale),
              account: account?.name ?? '',
            })}
          </Text>
          {f.omittedTransfers > 0 && (
            <Text c="dimmed" size="sm">
              {t('bills.forecast.omitted', { count: f.omittedTransfers })}
            </Text>
          )}
          <ForecastChart forecast={f} digits={digits} />
          <LowPoints forecast={f} digits={digits} locale={locale} />
        </>
      )}
    </Stack>
  )
}

export function BillsPage() {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const units = useMinorUnits()
  if (units.isPending) return <Loader aria-label={t('bills.loading')} />
  if (units.isError) return <Alert color="red">{t('bills.failed')}</Alert>
  return (
    <Stack>
      <Title order={1}>{t('bills.title')}</Title>
      <BillsSection units={units.data} locale={locale} />
      <ForecastSection units={units.data} locale={locale} />
    </Stack>
  )
}
