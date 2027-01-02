import { Alert, Button, Group, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'

/**
 * Says beside a form that what it shows could not be read again, and offers the read once more. The
 * form stays, keeping what was typed; one whose action depends on the read holds it back meanwhile.
 */
export function ReadFailed({ message, onRetry }: { message: string; onRetry: () => void }) {
  const { t } = useTranslation()
  return (
    <Alert color="red" role="alert" mb="sm">
      <Group justify="space-between">
        <Text size="sm">{message}</Text>
        <Button size="xs" variant="default" onClick={onRetry}>
          {t('register.retry')}
        </Button>
      </Group>
    </Alert>
  )
}
