import { Alert, Button, Stack, Text, Title } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { RestoreBackup } from './BackupSettings'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'
import { useSecretsBlocked } from './useBook'

/** The server's code for this state, shown so that it can be looked up or reported. */
const CODE = 'BOOK_DAMAGED'

/**
 * Shown when the file at the book's place is damaged or is no book, so that it cannot be opened: it
 * offers to restore a backup in its place, and the file is then set aside (docs/schema-design.md
 * D13). What is wrong with the file is not said here: the server's log has the reason.
 */
export function DamagedBookPage() {
  const { t } = useTranslation()
  const blocked = useSecretsBlocked()
  const [restoring, setRestoring] = useState(false)

  if (restoring && !blocked) {
    return (
      <Stack gap="md" maw={560}>
        <Title order={1}>{t('book.backup.restoreTitle')}</Title>
        <RestoreBackup over="damaged" onBack={() => setRestoring(false)} />
      </Stack>
    )
  }
  return (
    <Stack gap="md" maw={560}>
      <Title order={1}>{t('book.damaged.title')}</Title>
      <Alert color="red" role="alert">
        <Text size="sm">{t(`errors.${CODE}`)}</Text>
        <Text size="sm" c="dimmed">
          {t('book.damaged.code', { code: CODE })}
        </Text>
      </Alert>
      <Text>{t('book.damaged.untouched')}</Text>
      {blocked ? (
        <SecretsBlockedNotice />
      ) : (
        <>
          <Text>{t('book.damaged.restoreIntro')}</Text>
          <Button w="fit-content" onClick={() => setRestoring(true)}>
            {t('book.backup.restoreTitle')}
          </Button>
        </>
      )}
    </Stack>
  )
}
