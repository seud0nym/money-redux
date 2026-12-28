import { Group, Loader, Text, Title } from '@mantine/core'
import { IconPencil, IconScale } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { Navigate, useParams } from 'react-router-dom'
import { useAccounts } from '../accounts/useAccounts'
import type { components } from '../api/schema'
import { RowAction } from '../app/RowAction'
import { canReconcile } from '../reconcile/statement'
import { Ledger } from '../register/Ledger'
import { cashLedgers, linkedCash } from './cashLedgers'
import type { CashLedger } from './cashLedgers'
import { useOwnEntries } from './useInvestmentTxns'
import { ViewLinks } from './ViewLinks'

type Account = components['schemas']['AccountSummary']

/**
 * The ledger of an investment account's cash: its linked cash account's or its own, and a choice
 * where there is more than one, each at its own address.
 */
export function CashView({ account }: { account: Account }) {
  const { t } = useTranslation()
  const { cashUid } = useParams()
  const all = useAccounts().data?.accounts ?? []
  const uid = account.uid ?? ''
  const own = useOwnEntries(uid, linkedCash(account, all).length > 0)
  // If it cannot be told whether its own ledger holds anything, it is listed rather than hidden.
  const ownEntries =
    account.balanceCents !== 0 || account.availableCents !== 0 || own.isError || own.data === true
  const ledgers = cashLedgers(account, all, ownEntries)
  const shown = cashUid ? ledgers.find((l) => l.account.uid === cashUid) : ledgers[0]
  const address = `/accounts/${uid}/cash`

  if (!shown) {
    if (cashUid === uid && own.isPending) return <Loader aria-label={t('register.loading')} />
    return <Navigate to={address} replace />
  }
  const cash = shown.account
  const name = (l: CashLedger) => (l.own ? t('investments.ownCash') : (l.account.name ?? ''))
  return (
    <>
      <Group justify="space-between">
        {ledgers.length > 1 ? (
          <ViewLinks
            label={t('investments.cashAccounts')}
            links={ledgers.map((l) => ({
              to: `${address}/${l.account.uid}`,
              label: l.account.closed && !l.own ? `${name(l)} ${t('accounts.closedTag')}` : name(l),
              current: l === shown,
            }))}
          />
        ) : (
          <Title order={2} size="h4">
            {name(shown)}
            {cash.closed && !shown.own && (
              <Text span c="dimmed" ml="xs">
                {t('accounts.closedTag')}
              </Text>
            )}
          </Title>
        )}
        {!shown.own && (
          <Group>
            {canReconcile(cash) && (
              <RowAction
                icon={IconScale}
                label={t('reconcile.startNamed', { name: cash.name })}
                title={t('reconcile.start')}
                to={`/accounts/${cash.uid}/reconcile`}
              />
            )}
            <RowAction
              icon={IconPencil}
              label={t('accounts.editNamed', { name: cash.name })}
              title={t('accounts.edit')}
              to={`/accounts/${cash.uid}/edit`}
            />
          </Group>
        )}
      </Group>
      <Ledger key={cash.uid} uid={cash.uid ?? ''} newEntries={shown.newEntries} />
    </>
  )
}
