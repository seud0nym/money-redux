import { Loader } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { Navigate, useParams } from 'react-router-dom'
import { InvestmentAccountPage } from '../investments/InvestmentAccountPage'
import type { InvestmentView } from '../investments/InvestmentAccountPage'
import { RegisterPage } from '../register/RegisterPage'
import { useAccounts } from './useAccounts'

/**
 * One account: an investment account's views, each at its own address, or any other account's
 * register, which has only the one.
 */
export function AccountPage({ view = 'transactions' }: { view?: InvestmentView }) {
  const { t } = useTranslation()
  const { uid = '' } = useParams()
  const { data, isPending } = useAccounts()
  if (isPending) return <Loader aria-label={t('register.loading')} />
  const account = data?.accounts?.find((a) => a.uid === uid)
  if (account?.kind === 'investment') {
    return <InvestmentAccountPage key={uid} account={account} view={view} />
  }
  if (account && view !== 'transactions') return <Navigate to={`/accounts/${uid}`} replace />
  // An account that is not in the list, or a list that cannot be read, is reported there.
  return <RegisterPage />
}
