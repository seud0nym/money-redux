import { List, Stack, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { ApiError } from '../api/errors'
import { formatDate } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'

/** What a write would do to reconciled transactions, for the user to confirm. */
export interface ReconciledChange {
  /** Stands for this question: sent back to confirm it, and refused if it is no longer the same. */
  confirm: number
  /** The finished statements they are on, which become unfinished. */
  statements: { accountUid: string; on: string }[]
  /** How many of them are on no statement, as those that Money reconciled are. */
  withoutStatement: number
}

/** The question in a refusal with `TXN_RECONCILED`; undefined for any other error. */
export function reconciledChange(err: unknown): ReconciledChange | undefined {
  if (!(err instanceof ApiError) || err.code !== 'TXN_RECONCILED') return undefined
  const { confirm, statementOn, accountUid, withoutStatement } = err.params
  const accounts = accountUid?.split(',') ?? []
  const statements = (statementOn?.split(',') ?? []).map((on, i) => ({
    on,
    accountUid: accounts[i] ?? '',
  }))
  // Shown as text or sent back, so nothing but what each should be is let through.
  if (!/^\d{1,16}$/.test(confirm ?? '') || !/^\d{1,6}$/.test(withoutStatement ?? '')) {
    return undefined
  }
  if (statements.some((s) => !/^\d{4}-\d{2}-\d{2}$/.test(s.on))) return undefined
  return { confirm: Number(confirm), statements, withoutStatement: Number(withoutStatement) }
}

/** Says which statements a change makes unfinished, and what it does to a transaction on none. */
export function ReconciledQuestion({
  change,
  accounts,
}: {
  change: ReconciledChange
  accounts: { uid?: string; name?: string }[]
}) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const { statements, withoutStatement } = change
  const named = statements.map((s) => ({
    key: `${s.accountUid} ${s.on}`,
    date: formatDate(s.on, locale),
    account:
      accounts.find((a) => a.uid === s.accountUid)?.name ??
      t('register.entry.reconciled.otherAccount'),
  }))
  return (
    <Stack gap="xs">
      {named.length === 1 && (
        <Text size="sm">
          {t('register.entry.reconciled.statement', {
            date: named[0].date,
            account: named[0].account,
          })}
        </Text>
      )}
      {named.length > 1 && (
        <>
          <Text size="sm">{t('register.entry.reconciled.statements')}</Text>
          <List size="sm">
            {named.map(({ key, date, account }) => (
              <List.Item key={key}>
                {t('register.entry.reconciled.statementItem', { date, account })}
              </List.Item>
            ))}
          </List>
        </>
      )}
      {named.length > 0 && (
        <Text size="sm">{t('register.entry.reconciled.unfinished', { count: named.length })}</Text>
      )}
      {withoutStatement > 0 && (
        <Text size="sm">
          {t('register.entry.reconciled.withoutStatement', {
            count: withoutStatement,
            number: new Intl.NumberFormat(locale).format(withoutStatement),
          })}
        </Text>
      )}
    </Stack>
  )
}
