import { Alert, Button, Group, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { useNavigate } from 'react-router-dom'
import { useKnownBookState, useOldPasswordKept } from './useBook'

/**
 * After an unlock with the recovery key that set no new password: says so until the book is next
 * closed or the password is changed in any window. Settings → Security changes the password, with the recovery key.
 */
export function OldPasswordNotice() {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const data = useKnownBookState()
  const kept = useOldPasswordKept()
  if (
    data?.state !== 'UNLOCKED' ||
    !data.encrypted ||
    !kept ||
    kept.stateNumber !== data.stateNumber ||
    (data.passwordChanges ?? 0) !== kept.passwordChanges
  ) {
    return null
  }
  return (
    <Alert color="yellow" role="status" mb="md">
      <Group justify="space-between" wrap="nowrap">
        <Text size="sm">
          {kept.keyFileUnusable ? t('book.notice.noPassword') : t('book.notice.oldPassword')}
        </Text>
        <Button
          size="compact-sm"
          variant="light"
          onClick={() => void navigate('/settings#security')}
        >
          {t('book.notice.setPassword')}
        </Button>
      </Group>
    </Alert>
  )
}
