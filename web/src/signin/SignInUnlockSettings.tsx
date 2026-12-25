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
  // What the form does, as chosen when it was opened: another window may change `on` meanwhile.
  const [action, setAction] = useState<'turnOn' | 'turnOff'>()
  const [own, setOwn] = useState('')
  const [bookPassword, setBookPassword] = useState('')
  // As for the machine key: a new recovery key not yet confirmed would be dropped on the server.
  const staged = useKeyChangeStaged()
  const busy = useBookChangeBusy() || staged
  const ready = own !== '' && (action === 'turnOff' || bookPassword !== '') && !busy

  const close = () => {
    setAction(undefined)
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
        ...(action === 'turnOff' ? {} : { bookPassword: new Secret(bookPassword) }),
      },
      {
        onSuccess: () => setAction(undefined),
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
          {action ? (
            <form onSubmit={submit} noValidate autoComplete="off">
              <Stack gap="sm">
                {action === 'turnOn' && <Text size="sm">{t('signIn.unlock.risk')}</Text>}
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
                {action === 'turnOn' && (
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
                    {t(`signIn.unlock.${action}`)}
                  </Button>
                  <Button variant="subtle" onClick={close} disabled={change.isPending}>
                    {t('signIn.people.cancel')}
                  </Button>
                </Group>
              </Stack>
            </form>
          ) : (
            <Button
              variant="default"
              w="fit-content"
              onClick={() => setAction(on ? 'turnOff' : 'turnOn')}
            >
              {on ? t('signIn.unlock.turnOff') : t('signIn.unlock.turnOn')}
            </Button>
          )}
        </>
      )}
    </Stack>
  )
}
