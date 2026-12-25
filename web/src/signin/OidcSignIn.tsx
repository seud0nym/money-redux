import { Alert, Button, Divider, Stack, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { useOidcError, useOidcSignIn } from './useSignIn'

/**
 * Signing in through the OIDC provider the server's operator set, beside a local account. The app
 * never sees that password, so it cannot unlock the book (docs/schema-design.md D18.5), and says so.
 */
export function OidcSignIn() {
  const { t } = useTranslation()
  const signIn = useOidcSignIn()
  const cameBackWith = useOidcError()
  const error = signIn.error ?? (signIn.isIdle ? cameBackWith : undefined)
  return (
    <Stack gap="sm">
      {error && (
        <Alert color="red" role="alert">
          {errorText(t, error)}
        </Alert>
      )}
      <Button w="fit-content" loading={signIn.isPending} onClick={() => signIn.mutate()}>
        {t('signIn.oidc.submit')}
      </Button>
      <Text size="sm">{t('signIn.oidc.hint')}</Text>
      <Divider label={t('signIn.oidc.or')} labelPosition="center" />
    </Stack>
  )
}
