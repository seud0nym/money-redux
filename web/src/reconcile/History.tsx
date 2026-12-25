import { Button, Stack, Table, Title } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import type { AccountSummary } from '../register/pickers'
import type { EntryContext } from '../register/draft'
import { RemoveStatement } from './RemoveStatement'
import { printed } from './statement'
import type { StatementList, StatementSummary } from './statement'

/** The account's finished statements, latest first; only the latest can be undone. */
export function History({
  list,
  card,
  ctx,
  accounts,
}: {
  list: StatementList
  card: boolean
  ctx: EntryContext
  accounts: AccountSummary[]
}) {
  const { t } = useTranslation()
  const [undoing, setUndoing] = useState<StatementSummary>()
  const finished = (list.statements ?? []).filter((s) => s.status === 'done')
  const date = dateFormatter(ctx.locale)
  const money = (cents: number) =>
    formatMoney(printed(cents, card), ctx.currency, ctx.minorUnits(ctx.currency), ctx.locale)

  return (
    <Stack gap="xs">
      <Title order={2} size="h4">
        {t('reconcile.history.title')}
      </Title>
      {finished.length === 0 ? (
        <span>{t('reconcile.history.none')}</span>
      ) : (
        <Table.ScrollContainer minWidth={0}>
          <Table>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t('reconcile.details.statementOn')}</Table.Th>
                <Table.Th ta="right">{t('reconcile.opening')}</Table.Th>
                <Table.Th ta="right">{t('reconcile.closing')}</Table.Th>
                <Table.Th />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {finished.map((s, i) => (
                <Table.Tr key={s.uid}>
                  <Table.Td>{date(s.statementOn ?? '')}</Table.Td>
                  <Table.Td ta="right">{money(s.openingBalanceCents)}</Table.Td>
                  <Table.Td ta="right">{money(s.closingBalanceCents)}</Table.Td>
                  <Table.Td ta="right">
                    {i === 0 && (
                      <Button size="xs" variant="default" onClick={() => setUndoing(s)}>
                        {t('reconcile.undo.button')}
                      </Button>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>
      )}
      {undoing && (
        <RemoveStatement
          statement={undoing}
          accountUid={list.accountUid ?? ''}
          accounts={accounts}
          onClose={() => setUndoing(undefined)}
          onRemoved={() => setUndoing(undefined)}
        />
      )}
    </Stack>
  )
}
