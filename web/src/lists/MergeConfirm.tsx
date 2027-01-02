import { Alert, Button, Group, Stack, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'

/** The last step of a merge, naming both: it cannot be undone. */
export function MergeConfirm({
  from,
  into,
  error,
  pending,
  disabled,
  onConfirm,
  onCancel,
}: {
  from: string
  into: string
  error?: string
  pending: boolean
  /** What was chosen could not be read again, so it is not merged meanwhile. */
  disabled: boolean
  onConfirm: () => void
  onCancel: () => void
}) {
  const { t } = useTranslation()
  return (
    <Stack>
      <Text fw={500}>{t('lists.merge.confirm', { from, into })}</Text>
      <Text>{t('lists.merge.warning', { from })}</Text>
      {error && (
        <Alert color="red" role="alert">
          {error}
        </Alert>
      )}
      <Group justify="flex-end">
        <Button variant="default" onClick={onCancel}>
          {t('lists.cancel')}
        </Button>
        <Button color="red" loading={pending} disabled={disabled} onClick={onConfirm}>
          {t('lists.merge.submit')}
        </Button>
      </Group>
    </Stack>
  )
}
