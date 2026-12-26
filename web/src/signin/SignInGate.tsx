import { Alert, Button, Center, Group, Loader, Text } from '@mantine/core'
import { type QueryClient, QueryClientProvider, useQueryClient } from '@tanstack/react-query'
import { useEffect, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { createQueryClient } from '../api/queryClient'
import { resetUnauthorized, useUnauthorized } from '../api/session'
import { forgetShownBook } from '../api/whichBook'
import { Frame } from '../app/Frame'
import { FirstAccountPage, SignInPage } from './SignInPage'
import { useSignInState } from './useSignIn'

/**
 * Shows the app until the server answers a request with 401 (or closes the socket because the
 * session ended), then the sign-in screen, or the first account's. In standalone mode there is no
 * signing in: the window's token is no longer accepted, and only opening the app again helps.
 *
 * Each sign-in has a query client of its own. A request that the last person's screens left under
 * way (a save, say) answers to theirs, and cannot put their data on the next person's screens.
 */
export function SignInGate({ children }: { children: ReactNode }) {
  const first = useQueryClient()
  const unauthorized = useUnauthorized()
  const [clients, setClients] = useState<{ now: QueryClient; ended?: QueryClient }>({ now: first })
  const [wasUnauthorized, setWasUnauthorized] = useState(false)
  if (unauthorized !== wasUnauthorized) {
    setWasUnauthorized(unauthorized)
    if (unauthorized) setClients({ now: createQueryClient(), ended: clients.now })
  }
  return (
    <QueryClientProvider client={clients.now}>
      {unauthorized ? <SignedOut ended={clients.ended} /> : children}
    </QueryClientProvider>
  )
}

function SignedOut({ ended }: { ended?: QueryClient }) {
  const { t } = useTranslation()
  const { data, error, refetch } = useSignInState()
  // The app's screens have gone, and with them all use of what they held.
  useEffect(() => ended?.clear(), [ended])
  // Whoever signs in next starts with the book they used last, not with this one's.
  useEffect(forgetShownBook, [])
  // Another tab of this browser has signed in, and its session is this window's too.
  const signedIn = data?.signedIn === true
  useEffect(() => {
    if (signedIn) resetUnauthorized()
  }, [signedIn])

  if (data && !signedIn) {
    const Page = data.firstAccountNeeded ? FirstAccountPage : SignInPage
    return (
      <Frame>
        <Page secretsAllowed={data.secretsAllowed} oidc={data.oidc} />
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
