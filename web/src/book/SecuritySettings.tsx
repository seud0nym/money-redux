import { Alert, Button, Group, PasswordInput, Stack, Text, Title } from '@mantine/core'
import { useEffect, useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { ConfirmRecoveryKey } from './ConfirmRecoveryKey'
import {
  EncryptBook,
  EncryptedBookActions,
  PlainCopyLeftNotice,
  RekeyDoneNotice,
} from './EncryptionSettings'
import { MachineKeySettings } from './MachineKeySettings'
import { RecoveryKeyView } from './RecoveryKeyView'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'
import { Secret, useKeyGeneration, useKnownBookState, useShowRecoveryKey } from './useBook'

/**
 * Settings → Security: for an encrypted book, *Show recovery key* after the password is typed again
 * (also in hex, for other programs), then changing the password, replacing the recovery key and
 * removing encryption, and the machine key (D18.5); for a plain book, the notice and *Encrypt this
 * book* (D18.6). The key is held
 * in this component's state only, and dropped by *Hide* or by leaving the page.
 */
export function SecuritySettings() {
  const { t } = useTranslation()
  const data = useKnownBookState()
  const show = useShowRecoveryKey()
  const [password, setPassword] = useState('')
  const [shown, setShown] = useState<{
    recoveryKey: string
    hex: string
    generation: number
  } | null>(null)
  const ready = data?.state === 'UNLOCKED'
  const generation = useKeyGeneration()

  // The plain-book notice's Encrypt action leads here.
  useEffect(() => {
    if (ready && window.location.hash === '#security') {
      document.getElementById('security')?.scrollIntoView()
    }
  }, [ready])

  if (!data || !ready) return null
  // A key shown before the recovery key was replaced, or encryption removed, no longer opens it.
  // Done in this window, the key generation says so. Done in another, the state number has moved,
  // and BookGate makes this screen afresh, without the key (D18.4).
  const current = shown?.generation === generation ? shown : null

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!password) return
    show.mutate(new Secret(password), {
      onSuccess: (keys) => {
        setShown({ ...keys, generation })
        // The key now lives only in this component's state, not in the mutation cache.
        show.reset()
      },
      onSettled: () => setPassword(''),
    })
  }

  return (
    <Stack gap="md" maw={560} id="security">
      <Title order={2}>{t('book.security.title')}</Title>
      <RekeyDoneNotice />
      <PlainCopyLeftNotice />
      {!data.encrypted ? (
        <>
          <Text>{t('book.notice.plain')}</Text>
          {data.secretsAllowed !== true ? <SecretsBlockedNotice /> : <EncryptBook />}
        </>
      ) : (
        <>
          <Text>{t('book.security.encrypted')}</Text>
          <Title order={3}>{t('book.security.showTitle')}</Title>
          {current ? (
            <>
              <RecoveryKeyView recoveryKey={current.recoveryKey} hex={current.hex} />
              <Text size="sm">{t('book.lost')}</Text>
              {data.recoveryKeyPending && (
                <ConfirmRecoveryKey label={t('book.security.confirmSaved')} />
              )}
              <Button variant="default" w="fit-content" onClick={() => setShown(null)}>
                {t('book.security.hide')}
              </Button>
            </>
          ) : data.secretsAllowed !== true ? (
            <SecretsBlockedNotice />
          ) : (
            <form onSubmit={submit} noValidate autoComplete="off">
              <Stack gap="sm">
                <Text size="sm">{t('book.security.showIntro')}</Text>
                {show.error && (
                  <Alert color="red" role="alert">
                    {errorText(t, show.error)}
                  </Alert>
                )}
                <PasswordInput
                  label={t('book.security.password')}
                  value={password}
                  onChange={(e) => setPassword(e.currentTarget.value)}
                  // The browser must not offer to save it (#250).
                  autoComplete="new-password"
                  maw={320}
                />
                <Group>
                  <Button type="submit" loading={show.isPending} disabled={!password}>
                    {t('book.security.show')}
                  </Button>
                </Group>
              </Stack>
            </form>
          )}
          {data.secretsAllowed === true && (
            <>
              <EncryptedBookActions />
              <MachineKeySettings />
            </>
          )}
        </>
      )}
    </Stack>
  )
}
