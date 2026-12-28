import { Alert, Button, PasswordInput, Stack, Text, TextInput, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { SecretsBlockedNotice } from '../book/SecretsBlockedNotice'
import { Secret } from '../book/useBook'
import { NewPasswordFields, useNewPassword } from './NewPasswordFields'
import { OidcSignIn } from './OidcSignIn'
import { useSignIn } from './useSignIn'

/** The name people sign in with: the browser may fill it in, and must not correct it. */
const NAME_INPUT = { autoComplete: 'username', autoCapitalize: 'none', spellCheck: false } as const

/** Whether this window may send a password, and whether there is an OIDC provider to sign in through. */
type SignInPageProps = { secretsAllowed: boolean; oidc: boolean }

/**
 * Server mode's sign-in (docs/architecture.md, Sign-in). Unlike the book's password, the browser may
 * offer to save this one: it is this person's own, and opens nothing without the server.
 */
export function SignInPage({ secretsAllowed, oidc }: SignInPageProps) {
  const { t } = useTranslation()
  const signIn = useSignIn()
  const [name, setName] = useState('')
  const [password, setPassword] = useState('')

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!name.trim() || !password) return
    signIn.mutate({ name, password: new Secret(password) }, { onSettled: () => setPassword('') })
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md" maw={480}>
        <Title order={1}>{t('signIn.title')}</Title>
        {secretsAllowed ? (
          <>
            {oidc && <OidcSignIn />}
            {signIn.error && (
              <Alert color="red" role="alert">
                {errorText(t, signIn.error)}
              </Alert>
            )}
            <TextInput
              {...NAME_INPUT}
              label={t('signIn.name')}
              value={name}
              onChange={(e) => setName(e.currentTarget.value)}
              autoFocus
            />
            <PasswordInput
              label={t('signIn.password')}
              value={password}
              onChange={(e) => setPassword(e.currentTarget.value)}
              autoComplete="current-password"
            />
            <Button
              type="submit"
              loading={signIn.isPending}
              disabled={!name.trim() || !password}
              w="fit-content"
            >
              {t('signIn.submit')}
            </Button>
            <Text size="sm">{t('signIn.forgot')}</Text>
          </>
        ) : (
          <SecretsBlockedNotice />
        )}
      </Stack>
    </form>
  )
}

/** Makes the first account, with the code only the server's operator can read, and signs in with it. */
export function FirstAccountPage({ secretsAllowed, oidc }: SignInPageProps) {
  const { t } = useTranslation()
  const signIn = useSignIn()
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const password = useNewPassword()

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!code.trim() || !name.trim() || !password.value) return
    // What was typed stays after a refusal: most often it is the code that is wrong.
    signIn.mutate({ name, password: new Secret(password.value), code: new Secret(code) })
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md" maw={480}>
        <Title order={1}>{oidc ? t('signIn.title') : t('signIn.first.title')}</Title>
        {!oidc && <Text>{t('signIn.first.intro')}</Text>}
        {secretsAllowed ? (
          <>
            {oidc && (
              <>
                <OidcSignIn />
                <Text>{t('signIn.first.introOidc')}</Text>
              </>
            )}
            {signIn.error && (
              <Alert color="red" role="alert">
                {errorText(t, signIn.error)}
              </Alert>
            )}
            <TextInput
              label={t('signIn.first.code')}
              description={t('signIn.first.codeHint')}
              value={code}
              onChange={(e) => setCode(e.currentTarget.value)}
              autoComplete="off"
              spellCheck={false}
            />
            <TextInput
              {...NAME_INPUT}
              label={t('signIn.name')}
              value={name}
              onChange={(e) => setName(e.currentTarget.value)}
            />
            <NewPasswordFields fields={password} />
            <Button
              type="submit"
              loading={signIn.isPending}
              disabled={!code.trim() || !name.trim() || !password.value}
              w="fit-content"
            >
              {t('signIn.first.submit')}
            </Button>
          </>
        ) : (
          <SecretsBlockedNotice />
        )}
      </Stack>
    </form>
  )
}
