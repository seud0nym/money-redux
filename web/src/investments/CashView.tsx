import { Group, Text, Title } from '@mantine/core'
import { IconPencil, IconScale } from '@tabler/icons-react'
import { useCallback, useState } from 'react'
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
  // The ledger with something typed in it that is not saved. It stays as it is, whatever changes in
  // the accounts elsewhere, such as another cash account linked in another window.
  const [typedIn, setTypedIn] = useState<string>()
  const onTyped = useCallback(
    (ledger: string, typed: boolean) => setTypedIn(typed ? ledger : undefined),
    [],
  )
  const asked = cashUid ?? typedIn
  // If it cannot be told whether its own ledger holds anything, it is listed rather than hidden.
  const ownEntries =
    asked === uid ||
    account.balanceCents !== 0 ||
    account.availableCents !== 0 ||
    own.isError ||
    own.data === true
  const ledgers = cashLedgers(account, all, ownEntries)
  const shown = asked ? ledgers.find((l) => l.account.uid === asked) : ledgers[0]
  const address = `/accounts/${uid}/cash`

  if (!shown) return <Navigate to={address} replace />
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
      <Ledger
        key={cash.uid}
        uid={cash.uid ?? ''}
        newEntries={shown.newEntries || typedIn === cash.uid}
        onTyped={onTyped}
      />
    </>
  )
}
