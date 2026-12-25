import { Alert, Anchor, Button, PasswordInput, Stack, Text, TextInput, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { RestoreBackup } from './BackupSettings'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'
import {
  type RecoveryAnswered,
  Secret,
  useKnownBookState,
  useSecretsBlocked,
  useUnlock,
} from './useBook'

/** Errors that mean the password cannot work: only the recovery key can open the book. */
const NEEDS_RECOVERY_KEY = new Set(['BOOK_KEY_FILE_MISSING', 'BOOK_KEY_FILE_INVALID'])

/**
 * The unlock screen: the book's password, or (Forgot password?) its recovery key. Neither is kept
 * once the request is sent, and the browser is not offered either to save (#250). A recovery key is
 * also handed to `onRecovery`, for the step that sets a new password with it (D18.3). For a book that
 * neither opens, it offers to restore a backup in its place (D13).
 */
export function UnlockPage({
  onRecovery,
}: {
  onRecovery?: (recoveryKey: string, keyFileUnusable: boolean) => RecoveryAnswered
}) {
  const { t } = useTranslation()
  const unlock = useUnlock()
  const blocked = useSecretsBlocked()
  const book = useKnownBookState()
  const viaOidc = book?.signedIn === true && book.hasSignInPassword === false
  const [password, setPassword] = useState('')
  const [recoveryKey, setRecoveryKey] = useState('')
  const [useRecovery, setUseRecovery] = useState(false)
  // Once the key file is known to be missing or unusable, only the recovery key can help.
  const [recoveryOnly, setRecoveryOnly] = useState(false)
  const [restoring, setRestoring] = useState(false)

  const err = unlock.error
  const recovery = useRecovery || recoveryOnly
  const onError = (e: Error) => {
    if (e instanceof ApiError && NEEDS_RECOVERY_KEY.has(e.code)) setRecoveryOnly(true)
  }

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (recovery) {
      if (!recoveryKey.trim()) return
      // Kept after a failure: a 56-character key with one typing error is fixed, not retyped.
      const key = recoveryKey.trim()
      unlock.mutate(
        { recoveryKey: new Secret(key), answered: onRecovery?.(key, recoveryOnly) },
        { onError },
      )
    } else {
      if (!password) return
      unlock.mutate(
        { password: new Secret(password) },
        { onSettled: () => setPassword(''), onError },
      )
    }
  }

  const switchTo = (toRecovery: boolean) => {
    unlock.reset()
    setPassword('')
    setRecoveryKey('')
    setUseRecovery(toRecovery)
  }

  if (blocked) {
    return (
      <Stack gap="md" maw={480}>
        <Title order={1}>{t('book.unlock.title')}</Title>
        <SecretsBlockedNotice />
      </Stack>
    )
  }

  if (restoring) {
    return (
      <Stack gap="md" maw={560}>
        <Title order={1}>{t('book.backup.restoreTitle')}</Title>
        <RestoreBackup over="locked" onBack={() => setRestoring(false)} />
      </Stack>
    )
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="md" maw={480}>
        <Title order={1}>
          {recovery ? t('book.unlock.recoveryTitle') : t('book.unlock.title')}
        </Title>
        <Text>{recovery ? t('book.unlock.recoveryIntro') : t('book.unlock.intro')}</Text>
        {viaOidc && !recovery && <Text>{t('book.unlock.oidc')}</Text>}
        {err && (
          <Alert color="red" role="alert">
            {errorText(t, err)}
          </Alert>
        )}
        {recovery ? (
          <TextInput
            label={t('book.unlock.recoveryKey')}
            value={recoveryKey}
            onChange={(e) => setRecoveryKey(e.currentTarget.value)}
            autoComplete="off"
            spellCheck={false}
            data-autofocus
          />
        ) : (
          <PasswordInput
            label={t('book.unlock.password')}
            value={password}
            onChange={(e) => setPassword(e.currentTarget.value)}
            // Not "current-password": the browser must not offer to save it (#250).
            autoComplete="new-password"
            data-autofocus
          />
        )}
        <Button type="submit" loading={unlock.isPending} w="fit-content">
          {t('book.unlock.submit')}
        </Button>
        {recovery ? (
          <>
            <Text size="sm">{t('book.lost')}</Text>
            {!recoveryOnly && (
              <Anchor component="button" type="button" onClick={() => switchTo(false)}>
                {t('book.unlock.usePassword')}
              </Anchor>
            )}
          </>
        ) : (
          <Anchor component="button" type="button" onClick={() => switchTo(true)} w="fit-content">
            {t('book.unlock.forgot')}
          </Anchor>
        )}
        <Text size="sm">{t('book.unlock.restoreIntro')}</Text>
        <Button
          variant="default"
          w="fit-content"
          disabled={unlock.isPending}
          onClick={() => {
            // What was typed goes with the form.
            switchTo(false)
            setRestoring(true)
          }}
        >
          {t('book.backup.restoreTitle')}
        </Button>
      </Stack>
    </form>
  )
}
