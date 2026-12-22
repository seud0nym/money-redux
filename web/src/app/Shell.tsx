import {
  ActionIcon,
  AppShell,
  Alert,
  Badge,
  Burger,
  Button,
  Drawer,
  Group,
  Image,
  Stack,
  Tooltip,
  useComputedColorScheme,
  useMantineColorScheme,
} from '@mantine/core'
import { useDisclosure, useMediaQuery } from '@mantine/hooks'
import { useTranslation } from 'react-i18next'
import { NavLink, Outlet } from 'react-router-dom'
import logoDark from '@brand/logo-dark.svg'
import logoLight from '@brand/logo-light.svg'
import { errorText } from '../api/errors'
import { useUnauthorized } from '../api/session'
import { useHealth } from '../api/useHealth'
import { PlainBookNotice } from '../book/PlainBookNotice'
import { RestorePendingNotice } from '../book/BackupSettings'
import { RecoveryKeyNotice } from '../book/RecoveryKeyNotice'
import { useKnownBookState, useLock, useSecretsBlocked } from '../book/useBook'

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

/** Lock now: shown for an encrypted book; closes it and shows the unlock screen in every window. */
function LockButton() {
  const { t } = useTranslation()
  const data = useKnownBookState()
  const lock = useLock()
  const blocked = useSecretsBlocked()
  // Not offered where the book could not be unlocked again (server mode, plain HTTP from the LAN).
  if (!data?.encrypted || blocked) return null
  return (
    <Tooltip label={lock.error ? errorText(t, lock.error) : t('book.lock')}>
      <Button
        variant="default"
        size="sm"
        loading={lock.isPending}
        color={lock.error ? 'red' : undefined}
        onClick={() => lock.mutate()}
      >
        {t('book.lock')}
      </Button>
    </Tooltip>
  )
}

/** The header's menu, in the order shown. */
const NAV_ENTRIES = [
  { to: '/', label: 'nav.home' },
  { to: '/accounts', label: 'nav.accounts' },
  { to: '/bills', label: 'nav.bills' },
  { to: '/investments', label: 'nav.investments' },
  { to: '/payees', label: 'nav.payees' },
  { to: '/categories', label: 'nav.categories' },
  { to: '/import', label: 'nav.import' },
  { to: '/settings', label: 'nav.settings' },
  { to: '/about', label: 'nav.about' },
] as const

/** Below this width the menu's entries do not fit on the header's one line. */
const NARROW_QUERY = '(max-width: 69.99em)'

function NavLinks({ onClick }: { onClick?: () => void }) {
  const { t } = useTranslation()
  return NAV_ENTRIES.map(({ to, label }) => (
    <NavLink key={to} to={to} end={to === '/'} onClick={onClick}>
      {t(label)}
    </NavLink>
  ))
}

/**
 * The narrow window's menu: a button that opens every entry in a drawer, with the server's state,
 * which the header has no room for. Only mounted while narrow, so it is closed after a resize.
 */
function NarrowMenu() {
  const { t } = useTranslation()
  const [opened, { toggle, close }] = useDisclosure(false)
  return (
    <>
      <Burger
        opened={opened}
        onClick={toggle}
        size="sm"
        aria-label={t('nav.openMenu')}
        aria-expanded={opened}
      />
      <Drawer
        opened={opened}
        onClose={close}
        title={t('nav.menu')}
        size="xs"
        closeButtonProps={{ 'aria-label': t('nav.closeMenu') }}
      >
        <Stack gap="lg" align="flex-start">
          <Stack component="nav" gap="lg" align="flex-start">
            <NavLinks onClick={close} />
          </Stack>
          <HealthBadge />
        </Stack>
      </Drawer>
    </>
  )
}

export function Shell() {
  const { t } = useTranslation()
  const unauthorized = useUnauthorized()
  const scheme = useComputedColorScheme('light')
  // Read at once, not after the first paint, so a narrow window never flashes the full menu.
  const narrow = useMediaQuery(NARROW_QUERY, false, { getInitialValueInEffect: false })
  return (
    <AppShell header={{ height: 64 }} padding="md">
      <AppShell.Header>
        <Group h="100%" px="md" justify="space-between" wrap="nowrap">
          <Group gap={narrow ? 'sm' : 'lg'} wrap="nowrap">
            {narrow && <NarrowMenu />}
            <Image
              src={scheme === 'dark' ? logoDark : logoLight}
              alt={t('app.logoAlt')}
              h={36}
              w="auto"
            />
            {!narrow && (
              <Group component="nav" gap="md">
                <NavLinks />
              </Group>
            )}
          </Group>
          <Group gap="sm" wrap="nowrap">
            {!narrow && <HealthBadge />}
            <LockButton />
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
        <PlainBookNotice />
        <RecoveryKeyNotice />
        <RestorePendingNotice />
        <Outlet />
      </AppShell.Main>
    </AppShell>
  )
}
