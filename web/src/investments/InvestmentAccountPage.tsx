import { Group, Stack, Title } from '@mantine/core'
import { IconPencil } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { Navigate } from 'react-router-dom'
import type { components } from '../api/schema'
import { useMinorUnits } from '../api/useCurrencies'
import { RowAction } from '../app/RowAction'
import { AccountSwitcher } from '../register/AccountSwitcher'
import { AtTxn } from '../register/AtTxn'
import { Ledger } from '../register/Ledger'
import { atTransaction } from '../register/place'
import classes from '../register/RegisterPage.module.css'
import { useFormatLocale } from '../settings/FormatSettings'
import { CashView } from './CashView'
import { HoldingsView } from './HoldingsView'
import { TransactionsView } from './TransactionsView'
import { ValuationForm } from './ValuationForm'
import { ViewLinks } from './ViewLinks'

type Account = components['schemas']['AccountSummary']

const VIEWS = ['transactions', 'cash', 'holdings'] as const
export type InvestmentView = (typeof VIEWS)[number]

/**
 * An investment account, as Money shows one: its investment transactions, the ledger of its cash,
 * and what it holds. One kept by valuation has only its valuations.
 */
export function InvestmentAccountPage({
  account,
  view,
}: {
  account: Account
  view: InvestmentView
}) {
  const { t } = useTranslation()
  const uid = account.uid ?? ''
  const home = `/accounts/${uid}`
  if (account.valueOnly && view !== 'transactions') return <Navigate to={home} replace />

  return (
    <Stack className={classes.page}>
      <Group justify="space-between">
        <Title order={1}>
          <AccountSwitcher uid={uid} name={account.name ?? ''} />
        </Title>
        <RowAction
          icon={IconPencil}
          label={t('accounts.editNamed', { name: account.name })}
          title={t('accounts.edit')}
          to={`${home}/edit`}
        />
      </Group>
      {account.valueOnly ? (
        <Valuations account={account} />
      ) : (
        <>
          <ViewLinks
            label={t('investments.views.label')}
            links={VIEWS.map((v) => ({
              to: v === 'transactions' ? home : `${home}/${v}`,
              label: t(`investments.views.${v}`),
              current: v === view,
            }))}
          />
          {view === 'transactions' && (
            <AtTxn uid={uid}>
              {(start) =>
                start && start !== 'not-found' && !start.investment ? (
                  // One of its own cash, which is in its own ledger.
                  <Navigate to={atTransaction(uid, start.uid, `/cash/${uid}`)} replace />
                ) : (
                  <TransactionsView account={account} start={start} />
                )
              }
            </AtTxn>
          )}
          {view === 'cash' && <CashView account={account} />}
          {view === 'holdings' && <HoldingsView uid={uid} />}
        </>
      )}
    </Stack>
  )
}

/** The valuations of an account kept by them, in its ledger, and the form for a new one. */
function Valuations({ account }: { account: Account }) {
  const locale = useFormatLocale()
  const units = useMinorUnits().data
  const { uid = '', currency = '' } = account
  return (
    <>
      {/* A valuation is a change in value, not a payment or a deposit. */}
      <Ledger uid={uid} newEntries={false} namedAs="asset" />
      {!account.closed && units && (
        <ValuationForm account={{ uid, currency }} units={units} locale={locale} />
      )}
    </>
  )
}
