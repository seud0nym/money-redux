import {
  ActionIcon,
  AppShell,
  Alert,
  Badge,
  Group,
  Image,
  Tooltip,
  useComputedColorScheme,
  useMantineColorScheme,
} from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { NavLink, Outlet } from 'react-router-dom'
import logoDark from '@brand/logo-dark.svg'
import logoLight from '@brand/logo-light.svg'
import { useUnauthorized } from '../api/session'
import { useHealth } from '../api/useHealth'
import { useImportEvents } from '../importer/useImport'

function ThemeToggle() {
  const { t } = useTranslation()
  const { setColorScheme } = useMantineColorScheme()
  const scheme = useComputedColorScheme('light')
  // Decorative glyph, not user-facing text.
  const icon = scheme === 'dark' ? '\u2600' : '\u263E'
  return (
    <Tooltip label={t('theme.toggle')}>
      <ActionIcon
        variant="default"
        size="lg"
        aria-label={t('theme.toggle')}
        onClick={() => setColorScheme(scheme === 'dark' ? 'light' : 'dark')}
      >
        <span aria-hidden="true">{icon}</span>
      </ActionIcon>
    </Tooltip>
  )
}

function HealthBadge() {
  const { t } = useTranslation()
  const { isPending, isError } = useHealth()
  const state = isPending ? 'loading' : isError ? 'failed' : 'ok'
  const color = { loading: 'gray', failed: 'red', ok: 'green' }[state]
  return (
    <Badge color={color} variant="light">
      {t('health.summary', { state: t(`health.${state}`) })}
    </Badge>
  )
}

export function Shell() {
  const { t } = useTranslation()
  useImportEvents()
  const unauthorized = useUnauthorized()
  const scheme = useComputedColorScheme('light')
  return (
    <AppShell header={{ height: 64 }} padding="md">
      <AppShell.Header>
        <Group h="100%" px="md" justify="space-between" wrap="nowrap">
          <Group gap="lg" wrap="nowrap">
            <Image
              src={scheme === 'dark' ? logoDark : logoLight}
              alt={t('app.logoAlt')}
              h={36}
              w="auto"
            />
            <Group component="nav" gap="md">
              <NavLink to="/" end>
                {t('nav.home')}
              </NavLink>
              <NavLink to="/bills">{t('nav.bills')}</NavLink>
              <NavLink to="/investments">{t('nav.investments')}</NavLink>
              <NavLink to="/import">{t('nav.import')}</NavLink>
              <NavLink to="/settings">{t('nav.settings')}</NavLink>
              <NavLink to="/about">{t('nav.about')}</NavLink>
            </Group>
          </Group>
          <Group gap="sm" wrap="nowrap">
            <HealthBadge />
            <ThemeToggle />
          </Group>
        </Group>
      </AppShell.Header>
      <AppShell.Main>
        {unauthorized && (
          <Alert color="red" role="alert" mb="md">
            {t('errors.UNAUTHORIZED')}
          </Alert>
        )}
        <Outlet />
      </AppShell.Main>
    </AppShell>
  )
}
