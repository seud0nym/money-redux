import { Alert, Badge, Button, Group, Loader, Stack, Table, Text, Title } from '@mantine/core'
import { IconCalendarCog, IconCheck, IconPencil, IconPlayerSkipForward } from '@tabler/icons-react'
import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link, useLocation } from 'react-router-dom'
import { errorText } from '../api/errors'
import { RowAction } from '../app/RowAction'
import { dateFormatter } from '../lib/date'
import { Amount } from '../app/Amount'
import { useMinorUnits } from '../api/useCurrencies'
import type { MinorUnits } from '../lib/currency'
import { useFormatLocale } from '../settings/FormatSettings'
import { OccurrenceModal } from './OccurrenceModal'
import { AccountsForecast } from './AccountsForecast'
import { BillName, billName } from './billName'
import { useAdvanceBill, useBills, type Bill } from './useBills'
import classes from './BillsPage.module.css'

function BillRow({
  bill,
  units,
  locale,
  onEnter,
  onSkip,
  onChange,
  busy,
}: {
  bill: Bill
  units: MinorUnits
  locale?: string
  onEnter: (b: Bill) => void
  onSkip: (b: Bill) => void
  onChange: (b: Bill) => void
  busy: boolean
}) {
  const { t } = useTranslation()
  const format = dateFormatter(locale)
  const date = (iso?: string) => (iso ? format(iso) : '')
  const canEnter = bill.accountUid != null && bill.linesMatch
  const name = billName(t, bill)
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
      <Table.Td>
        <BillName bill={bill} />
      </Table.Td>
      <Table.Td>{bill.accountName ?? t('bills.noAccount')}</Table.Td>
      <Table.Td ta="right">
        {bill.currency ? (
          <Amount cents={bill.amountCents} currency={bill.currency} units={units} locale={locale} />
        ) : null}
      </Table.Td>
      <Table.Td>
        <Group gap="xs" wrap="nowrap" justify="flex-end" className={classes.actions}>
          <RowAction
            icon={IconCheck}
            label={t('bills.enterFor', { payee: name, date: date(bill.dueOn) })}
            title={t('bills.enter')}
            disabled={!canEnter || busy}
            reason={
              canEnter ? undefined : t(bill.accountUid ? 'bills.splitsMismatch' : 'bills.noAccount')
            }
            onClick={() => onEnter(bill)}
          />
          <RowAction
            icon={IconPlayerSkipForward}
            label={t('bills.skipFor', { payee: name, date: date(bill.dueOn) })}
            title={t('bills.skip')}
            disabled={busy}
            onClick={() => onSkip(bill)}
          />
          <RowAction
            icon={IconCalendarCog}
            label={t('bills.changeFor', { payee: name, date: date(bill.dueOn) })}
            title={t('bills.changeTitle')}
            disabled={busy}
            onClick={() => onChange(bill)}
          />
          <RowAction
            icon={IconPencil}
            label={t('bills.editFor', { payee: name })}
            title={t('bills.editTitle')}
            to={`/bills/${encodeURIComponent(bill.scheduleUid ?? '')}/edit`}
          />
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
  const [changing, setChanging] = useState<Bill>()
  const failure = enter.error ?? skip.error
  const busy = enter.isPending || skip.isPending
  const run = (m: typeof enter) => (b: Bill) => {
    enter.reset()
    skip.reset()
    m.mutate(b)
  }

  return (
    <Stack gap="xs" component="section" aria-label={t('bills.upcoming')}>
      <Group justify="space-between">
        <Title order={2} size="h4">
          {t('bills.upcoming')}
        </Title>
        <Button component={Link} to="/bills/new" size="xs">
          {t('bills.new')}
        </Button>
      </Group>
      {failure && (
        <Alert color="red" role="alert">
          {errorText(t, failure)}
        </Alert>
      )}
      {bills.isPending && <Loader aria-label={t('bills.loading')} />}
      {bills.isError && <Alert color="red">{t('bills.failed')}</Alert>}
      {bills.data && bills.data.length === 0 && <Text c="dimmed">{t('bills.empty')}</Text>}
      {bills.data && bills.data.length > 0 && (
        <Table className={classes.table}>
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
                onChange={setChanging}
              />
            ))}
          </Table.Tbody>
        </Table>
      )}
      <OccurrenceModal
        // The row as last read, so a reload after a stale save shows where the occurrence is now.
        bill={
          changing &&
          (bills.data?.find(
            (b) =>
              b.scheduleUid === changing.scheduleUid && b.occurrenceOn === changing.occurrenceOn,
          ) ??
            changing)
        }
        units={units}
        locale={locale}
        onClose={() => setChanging(undefined)}
      />
    </Stack>
  )
}

/**
 * The forecast, brought into view when the address asks for it (`/bills#forecast`). That waits for
 * the bills above it, which would otherwise push it back down, and leaves room below so it can
 * reach the top before its own contents have loaded.
 */
function ForecastSection() {
  const wanted = useLocation().hash === '#forecast'
  // Home's bills panel has usually filled the cache, so wait for the refresh too.
  const settled = !useBills().isFetching
  const ref = useRef<HTMLDivElement>(null)
  // Once only: a later refresh, as after entering a bill, must not move the page.
  const done = useRef(false)

  useEffect(() => {
    if (!wanted || !settled || done.current) return
    done.current = true
    ref.current?.scrollIntoView()
  }, [wanted, settled])

  return (
    <div
      ref={ref}
      style={{
        scrollMarginTop: 'var(--app-shell-header-offset, 0px)',
        minHeight: wanted ? '100vh' : undefined,
      }}
    >
      <AccountsForecast />
    </div>
  )
}

export function BillsPage() {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const units = useMinorUnits()
  if (units.isPending) return <Loader aria-label={t('bills.loading')} />
  // A later read that fails is said above the page, and takes away no dialog being typed in.
  if (!units.data) return <Alert color="red">{t('bills.failed')}</Alert>
  return (
    <Stack>
      <Title order={1}>{t('bills.title')}</Title>
      {units.isError && <Alert color="red">{t('bills.failed')}</Alert>}
      <BillsSection units={units.data} locale={locale} />
      <ForecastSection />
    </Stack>
  )
}
