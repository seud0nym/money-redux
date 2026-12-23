import { Container, Group, Image, Stack, useComputedColorScheme } from '@mantine/core'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import logoDark from '@brand/logo-dark.svg'
import logoLight from '@brand/logo-light.svg'
import { SignOutButton } from '../signin/SignOutButton'

/** The frame of the screens before the app (sign-in, unlock, setup): the logo, no navigation, no book data. Signed in, one can sign out here too. */
export function Frame({ children }: { children: ReactNode }) {
  const { t } = useTranslation()
  const scheme = useComputedColorScheme('light')
  return (
    <Container size="sm" py="xl">
      <Stack gap="xl">
        <Group justify="space-between" align="flex-start" wrap="nowrap">
          <Image
            src={scheme === 'dark' ? logoDark : logoLight}
            alt={t('app.logoAlt')}
            h={96}
            w="auto"
            fit="contain"
          />
          <SignOutButton />
        </Group>
        {children}
      </Stack>
    </Container>
  )
}
