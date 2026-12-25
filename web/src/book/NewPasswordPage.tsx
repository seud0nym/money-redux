import { Alert, Button, Group, Stack, Text, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { NewPassword } from './EncryptionSettings'
import { Secret, useChangePassword, useKnownBookState } from './useBook'

/**
 * *Set a new password*, after an unlock with the recovery key (docs/schema-design.md D18.3): the
 * data key is wrapped again under it, which also replaces a key file that is missing or invalid.
 * *Later* skips it.
 */
export function NewPasswordPage({
  recoveryKey,
  onDone,
}: {
  recoveryKey: string
  onDone: () => void
}) {
  const { t } = useTranslation()
  const change = useChangePassword()
  const signedIn = useKnownBookState()?.signedIn === true
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [tried, setTried] = useState(false)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setTried(true)
    if (!password || password !== again) return
    change.mutate(
      { recoveryKey: new Secret(recoveryKey), newPassword: new Secret(password), changed: onDone },
      {
        onError: () => {
          setPassword('')
          setAgain('')
          setTried(false)
        },
      },
    )
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="md" maw={480}>
        <Title order={1}>{t('book.newPassword.title')}</Title>
        <Text>{t('book.newPassword.intro')}</Text>
        {signedIn && <Text>{t('book.security.changeSignInUnlock')}</Text>}
        {change.error && (
          <Alert color="red" role="alert">
            {errorText(t, change.error)}
          </Alert>
        )}
        <NewPassword
          password={password}
          again={again}
          onPassword={setPassword}
          onAgain={setAgain}
          tried={tried}
          labels={{
            password: t('book.security.newPassword'),
            again: t('book.security.newPasswordAgain'),
          }}
        />
        <Group>
          <Button type="submit" loading={change.isPending} disabled={!password}>
            {t('book.newPassword.submit')}
          </Button>
          <Button variant="subtle" onClick={onDone} disabled={change.isPending}>
            {t('book.newPassword.later')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
