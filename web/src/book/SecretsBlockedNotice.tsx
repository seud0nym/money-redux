import { Alert } from '@mantine/core'
import { useTranslation } from 'react-i18next'

/**
 * Shown in place of a password or recovery-key field when this window may not send one: the server
 * would refuse it (`SECRET_NEEDS_TLS`), and by then it would already have crossed the network.
 */
export function SecretsBlockedNotice() {
  const { t } = useTranslation()
  return (
    <Alert color="yellow" role="alert" data-testid="secrets-blocked">
      {t('errors.SECRET_NEEDS_TLS')}
    </Alert>
  )
}
