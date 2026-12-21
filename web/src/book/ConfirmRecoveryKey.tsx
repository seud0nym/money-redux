import { Alert, Button, Group, Stack, TextInput } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { Secret, useConfirmRecoveryKey } from './useBook'

/**
 * The last group of the recovery key shown above it, typed back to confirm that the key is saved:
 * for a book an import made, whose key could not be confirmed before the book existed (D18.10).
 */
export function ConfirmRecoveryKey({
  label,
  onDone,
}: {
  /** The button's text. */
  label: string
  onDone?: () => void
}) {
  const { t } = useTranslation()
  const confirm = useConfirmRecoveryKey()
  const [lastGroup, setLastGroup] = useState('')

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!lastGroup.trim()) return
    confirm.mutate(new Secret(lastGroup.trim()), { onSuccess: onDone })
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="md">
        {confirm.error && (
          <Alert color="red" role="alert">
            {errorText(t, confirm.error)}
          </Alert>
        )}
        <TextInput
          label={t('book.setup.lastGroup')}
          value={lastGroup}
          onChange={(e) => setLastGroup(e.currentTarget.value)}
          autoComplete="off"
          spellCheck={false}
          maxLength={9}
          w={220}
        />
        <Group>
          <Button type="submit" loading={confirm.isPending} disabled={!lastGroup.trim()}>
            {label}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
