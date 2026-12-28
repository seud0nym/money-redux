import { Group, Stack, Title } from '@mantine/core'
import { IconPencil } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { Navigate } from 'react-router-dom'
import type { components } from '../api/schema'
import { useMinorUnits } from '../api/useCurrencies'
import { RowAction } from '../app/RowAction'
import { AccountSwitcher } from '../register/AccountSwitcher'
import { Ledger } from '../register/Ledger'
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
          {view === 'transactions' && <TransactionsView account={account} />}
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
      <Ledger uid={uid} newEntries={false} />
      {!account.closed && units && (
        <ValuationForm account={{ uid, currency }} units={units} locale={locale} />
      )}
    </>
  )
}
