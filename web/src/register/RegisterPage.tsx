import { Group, Stack, Title } from '@mantine/core'
import { IconPencil, IconScale } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { useParams } from 'react-router-dom'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { RowAction } from '../app/RowAction'
import { canReconcile } from '../reconcile/statement'
import { AccountSwitcher } from './AccountSwitcher'
import { Ledger } from './Ledger'
import classes from './RegisterPage.module.css'

/** One account's page: its register. An investment account has {@link InvestmentAccountPage}. */
export function RegisterPage() {
  const { t } = useTranslation()
  const { uid = '' } = useParams()
  const account = useAccount(uid)
  const accounts = useAccounts()
  const summary = accounts.data?.accounts?.find((a) => a.uid === uid)
  const reconcilable = account.data && summary && canReconcile(summary)

  return (
    <Stack className={classes.page}>
      <Group justify="space-between">
        <Title order={1}>
          <AccountSwitcher
            uid={uid}
            name={account.data?.name ?? summary?.name ?? t('register.title')}
          />
        </Title>
        <Group>
          {reconcilable && (
            <RowAction
              icon={IconScale}
              label={t('reconcile.startNamed', { name: account.data?.name ?? summary?.name ?? '' })}
              title={t('reconcile.start')}
              to={`/accounts/${uid}/reconcile`}
            />
          )}
          {account.data && (
            <RowAction
              icon={IconPencil}
              label={t('accounts.editNamed', { name: account.data.name })}
              title={t('accounts.edit')}
              to={`/accounts/${uid}/edit`}
            />
          )}
        </Group>
      </Group>
      <Ledger key={uid} uid={uid} />
    </Stack>
  )
}
