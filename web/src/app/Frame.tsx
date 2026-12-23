import { Container, Image, Stack, useComputedColorScheme } from '@mantine/core'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import logoDark from '@brand/logo-dark.svg'
import logoLight from '@brand/logo-light.svg'

/** The frame of the screens before the app (sign-in, unlock, setup): the logo, no navigation, no book data. */
export function Frame({ children }: { children: ReactNode }) {
  const { t } = useTranslation()
  const scheme = useComputedColorScheme('light')
  return (
    <Container size="sm" py="xl">
      <Stack gap="xl">
        <Image
          src={scheme === 'dark' ? logoDark : logoLight}
          alt={t('app.logoAlt')}
          h={96}
          w="auto"
          fit="contain"
          style={{ alignSelf: 'flex-start' }}
        />
        {children}
      </Stack>
    </Container>
  )
}
