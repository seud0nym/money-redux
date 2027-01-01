import { Alert, Button, Stack, Text, Title } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { RestoreBackup } from './BackupSettings'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'
import { useReopen, useSecretsBlocked } from './useBook'

/**
 * Shown when a plain book did not reopen after a change to it (#313): it has no password, so it is
 * only opened again, or a backup restored in its place.
 */
export function ReopenPage() {
  const { t } = useTranslation()
  const reopen = useReopen()
  const blocked = useSecretsBlocked()
  const [restoring, setRestoring] = useState(false)

  if (restoring && !blocked) {
    return (
      <Stack gap="md" maw={560}>
        <Title order={1}>{t('book.backup.restoreTitle')}</Title>
        <RestoreBackup over="locked" onBack={() => setRestoring(false)} />
      </Stack>
    )
  }
  return (
    <Stack gap="md" maw={560}>
      <Title order={1}>{t('book.reopen.title')}</Title>
      <Text>{t('book.reopen.intro')}</Text>
      {reopen.error && (
        <Alert color="red" role="alert">
          {errorText(t, reopen.error)}
        </Alert>
      )}
      <Button w="fit-content" loading={reopen.isPending} onClick={() => reopen.mutate()}>
        {t('book.reopen.submit')}
      </Button>
      <Text size="sm">{t('book.reopen.stillNot')}</Text>
      {blocked ? (
        <SecretsBlockedNotice />
      ) : (
        <>
          <Text size="sm">{t('book.reopen.restoreIntro')}</Text>
          <Button
            variant="default"
            w="fit-content"
            disabled={reopen.isPending}
            onClick={() => setRestoring(true)}
          >
            {t('book.backup.restoreTitle')}
          </Button>
        </>
      )}
    </Stack>
  )
}
