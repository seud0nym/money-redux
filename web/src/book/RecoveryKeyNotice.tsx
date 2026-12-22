import { Alert, Button, Group, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { useNavigate } from 'react-router-dom'
import { useKnownBookState } from './useBook'

/**
 * *You have not saved your recovery key*, on a book an import made, until the user confirms the key
 * (docs/schema-design.md D18.10): the window that ran the import was closed first, or the book was
 * locked. It cannot be hidden. Settings shows the key again and takes the confirmation.
 */
export function RecoveryKeyNotice() {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const data = useKnownBookState()
  if (data?.state !== 'UNLOCKED' || !data.recoveryKeyPending) return null
  return (
    <Alert color="yellow" role="status" mb="md">
      <Group justify="space-between" wrap="nowrap">
        <Text size="sm">{t('book.notice.recoveryKey')}</Text>
        <Button
          size="compact-sm"
          variant="light"
          onClick={() => void navigate('/settings#security')}
        >
          {t('book.notice.saveRecoveryKey')}
        </Button>
      </Group>
    </Alert>
  )
}
