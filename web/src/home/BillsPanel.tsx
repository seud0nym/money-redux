import { Alert, Anchor, Badge, Loader, Table, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { readFailure } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount } from '../app/Amount'
import { BillName } from '../bills/billName'
import { useBills, type Bill } from '../bills/useBills'
import { dateFormatter } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'

const SHOWN = 5

/** Overdue bills first, then by due date (`YYYY-MM-DD`, so text order is date order). */
function byUrgency(a: Bill, b: Bill): number {
  return Number(b.overdue) - Number(a.overdue) || (a.dueOn ?? '').localeCompare(b.dueOn ?? '')
}

function NextBills() {
  const { t } = useTranslation()
  const bills = useBills()
  const units = useMinorUnits()
  const locale = useFormatLocale()

  if (bills.isPending || units.isPending) return <Loader aria-label={t('bills.loading')} />
  if (bills.isError || units.isError)
    return <Alert color="red">{readFailure(t, t('bills.failed'), bills.error)}</Alert>
  if (bills.data.length === 0) return <Text c="dimmed">{t('bills.empty')}</Text>

  const date = dateFormatter(locale)
  return (
    <Table>
      <Table.Thead>
        <Table.Tr>
          <Table.Th>{t('bills.due')}</Table.Th>
          <Table.Th>{t('bills.payee')}</Table.Th>
          <Table.Th ta="right">{t('bills.amount')}</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {[...bills.data]
          .sort(byUrgency)
          .slice(0, SHOWN)
          .map((b) => (
            <Table.Tr key={`${b.scheduleUid}:${b.occurrenceOn}`}>
              <Table.Td>
                {b.dueOn && date(b.dueOn)}
                {b.overdue && (
                  <Badge color="red" variant="light" ml="xs">
                    {t('bills.overdue')}
                  </Badge>
                )}
              </Table.Td>
              <Table.Td>
                <Anchor component={Link} to="/bills">
                  <BillName bill={b} />
                </Anchor>
              </Table.Td>
              <Table.Td ta="right">
                {b.accountUid && b.currency ? (
                  <Amount
                    cents={b.amountCents}
                    currency={b.currency}
                    units={units.data}
                    locale={locale}
                  />
                ) : null}
              </Table.Td>
            </Table.Tr>
          ))}
      </Table.Tbody>
    </Table>
  )
}

export function BillsPanel() {
  const { t } = useTranslation()
  return (
    <>
      <NextBills />
      <Anchor component={Link} to="/bills">
        {t('home.bills.more')}
      </Anchor>
    </>
  )
}
