import { Alert, Button, Group, PasswordInput, Stack, Text, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { Secret, useBookChangeBusy, useKeyChangeStaged, useKnownBookState } from '../book/useBook'
import { useChangeSignInUnlock, useSignInUnlock } from './useSignIn'

/**
 * Settings → People: whether one's own sign-in password also unlocks the book
 * (docs/schema-design.md D18.5). Turning it on needs the book's password too. Only for an open,
 * encrypted book, in a window that may send secrets.
 */
export function SignInUnlockSettings() {
  const book = useKnownBookState()
  return book?.state === 'UNLOCKED' && book.encrypted ? <SignInUnlock /> : null
}

function SignInUnlock() {
  const { t } = useTranslation()
  const { data: on, isError } = useSignInUnlock()
  const change = useChangeSignInUnlock()
  const [open, setOpen] = useState(false)
  const [own, setOwn] = useState('')
  const [bookPassword, setBookPassword] = useState('')
  // As for the machine key: a new recovery key not yet confirmed would be dropped on the server.
  const staged = useKeyChangeStaged()
  const busy = useBookChangeBusy() || staged
  const ready = own !== '' && (on || bookPassword !== '') && !busy

  const close = () => {
    setOpen(false)
    setOwn('')
    setBookPassword('')
    change.reset()
  }

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!ready) return
    change.mutate(
      {
        ownPassword: new Secret(own),
        ...(on ? {} : { bookPassword: new Secret(bookPassword) }),
      },
      {
        onSuccess: () => setOpen(false),
        onSettled: () => {
          setOwn('')
          setBookPassword('')
        },
      },
    )
  }

  return (
    <Stack gap="sm" maw={420}>
      <Title order={3}>{t('signIn.unlock.title')}</Title>
      <Text size="sm">{t('signIn.unlock.intro')}</Text>
      {isError ? (
        <Alert color="red" role="alert">
          {t('signIn.unlock.stateFailed')}
        </Alert>
      ) : on === undefined ? null : (
        <>
          <Text size="sm" data-testid="sign-in-unlock-state">
            {on ? t('signIn.unlock.on') : t('signIn.unlock.off')}
          </Text>
          {open ? (
            <form onSubmit={submit} noValidate autoComplete="off">
              <Stack gap="sm">
                {!on && <Text size="sm">{t('signIn.unlock.risk')}</Text>}
                {change.error && (
                  <Alert color="red" role="alert">
                    {errorText(t, change.error)}
                  </Alert>
                )}
                {staged && <Alert color="yellow">{t('signIn.unlock.waitForRotate')}</Alert>}
                <PasswordInput
                  label={t('signIn.unlock.ownPassword')}
                  value={own}
                  onChange={(e) => setOwn(e.currentTarget.value)}
                  autoComplete="current-password"
                />
                {!on && (
                  <PasswordInput
                    label={t('signIn.unlock.bookPassword')}
                    value={bookPassword}
                    onChange={(e) => setBookPassword(e.currentTarget.value)}
                    // The browser must not offer to save it (#250).
                    autoComplete="new-password"
                  />
                )}
                <Group>
                  <Button type="submit" loading={change.isPending} disabled={!ready}>
                    {on ? t('signIn.unlock.turnOff') : t('signIn.unlock.turnOn')}
                  </Button>
                  <Button variant="subtle" onClick={close} disabled={change.isPending}>
                    {t('signIn.people.cancel')}
                  </Button>
                </Group>
              </Stack>
            </form>
          ) : (
            <Button variant="default" w="fit-content" onClick={() => setOpen(true)}>
              {on ? t('signIn.unlock.turnOff') : t('signIn.unlock.turnOn')}
            </Button>
          )}
        </>
      )}
    </Stack>
  )
}
