import { Alert, Button, Center, Group, Loader, Text } from '@mantine/core'
import { useQueryClient } from '@tanstack/react-query'
import { useEffect, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { resetUnauthorized, useUnauthorized } from '../api/session'
import { Frame } from '../app/Frame'
import { FirstAccountPage, SignInPage } from './SignInPage'
import { forgetEverything, useSignInState } from './useSignIn'

/**
 * Shows the app until the server answers a request with 401 (or closes the socket because the
 * session ended), then the sign-in screen, or the first account's. In standalone mode there is no
 * signing in: the window's token is no longer accepted, and only opening the app again helps.
 */
export function SignInGate({ children }: { children: ReactNode }) {
  return useUnauthorized() ? <SignedOut /> : children
}

function SignedOut() {
  const { t } = useTranslation()
  const client = useQueryClient()
  const { data, error, refetch } = useSignInState()
  // The app's screens have gone, and with them all use of what they held.
  useEffect(() => forgetEverything(client), [client])
  // Another tab of this browser has signed in, and its session is this window's too.
  const signedIn = data?.signedIn === true
  useEffect(() => {
    if (signedIn) resetUnauthorized()
  }, [signedIn])

  if (data && !signedIn) {
    const Page = data.firstAccountNeeded ? FirstAccountPage : SignInPage
    return (
      <Frame>
        <Page secretsAllowed={data.secretsAllowed} />
      </Frame>
    )
  }
  if (error) {
    // Standalone refuses this request like any other without its token.
    const standalone = error instanceof ApiError && error.code === 'UNAUTHORIZED'
    return (
      <Frame>
        <Alert color="red" role="alert">
          <Group gap="sm">
            <Text>{errorText(t, error)}</Text>
            {!standalone && (
              <Button variant="subtle" size="compact-sm" onClick={() => void refetch()}>
                {t('signIn.retry')}
              </Button>
            )}
          </Group>
        </Alert>
      </Frame>
    )
  }
  return (
    <Center h="50vh">
      <Loader aria-label={t('signIn.loading')} />
    </Center>
  )
}
