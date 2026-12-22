import { Alert, Button, Group, Loader, Stack, Text, Title } from '@mantine/core'
import { useCallback, useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { ConfirmRecoveryKey } from './ConfirmRecoveryKey'
import { RecoveryKeyView } from './RecoveryKeyView'
import { Secret, useClaimRecoveryKey } from './useBook'

/**
 * After this window's import made an encrypted book: its recovery key, claimed with the import's
 * token, which must be confirmed before the book is shown (docs/schema-design.md D18.3, D18.10).
 * The key is held in this component's state only. A token that is no longer good (the book was
 * locked since, or the key confirmed) ends the screen; the app's notice then leads to Settings.
 */
export function ClaimRecoveryKeyPage({
  claimToken,
  onDone,
}: {
  claimToken: string
  onDone: () => void
}) {
  const { t } = useTranslation()
  const { mutate, reset, error } = useClaimRecoveryKey()
  const [recoveryKey, setRecoveryKey] = useState<string | null>(null)

  const claim = useCallback(() => {
    mutate(new Secret(claimToken), {
      onSuccess: (key) => {
        setRecoveryKey(key)
        // The key now lives only in this component's state, not in the mutation cache.
        reset()
      },
      onError: (e) => {
        if (e instanceof ApiError && e.code === 'RECOVERY_CLAIM_INVALID') onDone()
      },
    })
  }, [mutate, reset, claimToken, onDone])
  useEffect(claim, [claim])

  return (
    <Stack gap="md" maw={560}>
      <Title order={1}>{t('book.setup.keyTitle')}</Title>
      <Text>{t('book.claim.intro')}</Text>
      <Text>{t('book.setup.keyIntro')}</Text>
      {recoveryKey ? (
        <>
          <RecoveryKeyView recoveryKey={recoveryKey} />
          <Text size="sm">{t('book.lost')}</Text>
          <ConfirmRecoveryKey label={t('book.claim.confirm')} onDone={onDone} />
        </>
      ) : error ? (
        <Alert color="red" role="alert">
          <Group gap="sm">
            <Text>{errorText(t, error)}</Text>
            <Button variant="subtle" size="compact-sm" onClick={claim}>
              {t('book.retry')}
            </Button>
          </Group>
        </Alert>
      ) : (
        <Loader aria-label={t('book.claim.loading')} />
      )}
    </Stack>
  )
}
