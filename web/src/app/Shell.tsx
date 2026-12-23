import {
  ActionIcon,
  AppShell,
  Alert,
  Badge,
  Box,
  Burger,
  Drawer,
  Group,
  Image,
  Stack,
  Tooltip,
  UnstyledButton,
  useComputedColorScheme,
  useMantineColorScheme,
} from '@mantine/core'
import { useDisclosure } from '@mantine/hooks'
import {
  IconCalendarDue,
  IconBuildingBank,
  IconChartLine,
  IconFileImport,
  IconHome,
  IconInfoCircle,
  IconLock,
  IconLogout,
  IconMoon,
  IconSettings,
  IconSun,
  IconTags,
  IconUsers,
} from '@tabler/icons-react'
import { type Ref, useLayoutEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { NavLink, Outlet } from 'react-router-dom'
import logoDark from '@brand/logo-dark.svg'
import logoLight from '@brand/logo-light.svg'
import { errorText } from '../api/errors'
import { useUnauthorized } from '../api/session'
import { useHealth } from '../api/useHealth'
import { OldPasswordNotice } from '../book/OldPasswordNotice'
import { PlainBookNotice } from '../book/PlainBookNotice'
import { RestorePendingNotice } from '../book/BackupSettings'
import { RecoveryKeyNotice } from '../book/RecoveryKeyNotice'
import { useKnownBookState, useLock, useSecretsBlocked } from '../book/useBook'
import { useSignOut } from '../signin/useSignIn'
import classes from './Shell.module.css'

/** The header's icon buttons, menu and actions alike. */
const ICON_BUTTON = { variant: 'subtle', color: 'gray', size: 'lg' } as const

const ICON = { size: 22, stroke: 1.7, 'aria-hidden': true } as const

/** Between the menu's icons, in pixels. */
const MENU_GAP = 4

/** A tooltip for keyboard users too; Mantine's own shows on hover only. */
const TOOLTIP_EVENTS = { hover: true, focus: true, touch: false }

function ThemeToggle() {
  const { t } = useTranslation()
  const { setColorScheme } = useMantineColorScheme()
  const scheme = useComputedColorScheme('light')
  const Icon = scheme === 'dark' ? IconSun : IconMoon
  return (
    <Tooltip label={t('theme.toggle')} events={TOOLTIP_EVENTS}>
      <ActionIcon
        {...ICON_BUTTON}
        className={classes.icon}
        aria-label={t('theme.toggle')}
        onClick={() => setColorScheme(scheme === 'dark' ? 'light' : 'dark')}
      >
        <Icon {...ICON} />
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
    <Tooltip label={lock.error ? errorText(t, lock.error) : t('book.lock')} events={TOOLTIP_EVENTS}>
      <ActionIcon
        {...ICON_BUTTON}
        // A failed lock stands out, in a filled button rather than by the icon's colour alone.
        variant={lock.error ? 'filled' : ICON_BUTTON.variant}
        color={lock.error ? 'red' : ICON_BUTTON.color}
        className={lock.error ? undefined : classes.icon}
        aria-label={t('book.lock')}
        loading={lock.isPending}
        onClick={() => lock.mutate()}
      >
        <IconLock {...ICON} />
      </ActionIcon>
    </Tooltip>
  )
}

/** Sign out: in server mode, where signing in is needed; for every window of this browser. */
function SignOutButton() {
  const { t } = useTranslation()
  const signedIn = useKnownBookState()?.signedIn
  const signOut = useSignOut()
  if (!signedIn) return null
  return (
    <Tooltip
      label={signOut.error ? errorText(t, signOut.error) : t('signIn.out')}
      events={TOOLTIP_EVENTS}
    >
      <ActionIcon
        {...ICON_BUTTON}
        variant={signOut.error ? 'filled' : ICON_BUTTON.variant}
        color={signOut.error ? 'red' : ICON_BUTTON.color}
        className={signOut.error ? undefined : classes.icon}
        aria-label={t('signIn.out')}
        loading={signOut.isPending}
        onClick={() => signOut.mutate()}
      >
        <IconLogout {...ICON} />
      </ActionIcon>
    </Tooltip>
  )
}

/** The header's menu, in the order shown. */
const NAV_ENTRIES = [
  { to: '/', label: 'nav.home', icon: IconHome },
  { to: '/accounts', label: 'nav.accounts', icon: IconBuildingBank },
  { to: '/bills', label: 'nav.bills', icon: IconCalendarDue },
  { to: '/investments', label: 'nav.investments', icon: IconChartLine },
  { to: '/payees', label: 'nav.payees', icon: IconUsers },
  { to: '/categories', label: 'nav.categories', icon: IconTags },
  { to: '/import', label: 'nav.import', icon: IconFileImport },
  { to: '/settings', label: 'nav.settings', icon: IconSettings },
  { to: '/about', label: 'nav.about', icon: IconInfoCircle },
] as const

/** The full menu: an icon each, named by its tooltip. The router sets `aria-current`. */
function IconMenu() {
  const { t } = useTranslation()
  return NAV_ENTRIES.map(({ to, label, icon: Icon }) => (
    <Tooltip key={to} label={t(label)} events={TOOLTIP_EVENTS}>
      <ActionIcon
        {...ICON_BUTTON}
        component={NavLink}
        to={to}
        end={to === '/'}
        className={`${classes.icon} ${classes.entry}`}
        aria-label={t(label)}
      >
        <Icon {...ICON} />
      </ActionIcon>
    </Tooltip>
  ))
}

/** The drawer's menu, with the names in words: touch screens have no tooltips. */
function DrawerMenu({ onClick }: { onClick: () => void }) {
  const { t } = useTranslation()
  return NAV_ENTRIES.map(({ to, label, icon: Icon }) => (
    <UnstyledButton
      key={to}
      component={NavLink}
      to={to}
      end={to === '/'}
      className={classes.drawerEntry}
      onClick={onClick}
    >
      <Icon {...ICON} />
      {t(label)}
    </UnstyledButton>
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
          <Stack component="nav" gap="xs" align="stretch" w="100%">
            <DrawerMenu onClick={close} />
          </Stack>
          <HealthBadge />
        </Stack>
      </Drawer>
    </>
  )
}

/** Spare pixels: `offsetWidth` is rounded to whole ones, and a sum of three can fall short. */
const ROUNDING = 4

/**
 * Whether the full menu fits on the header's one line, which depends on the language as much as on
 * the window. It is measured from a hidden copy of the menu and the server's state, so the answer
 * is the same whichever form of the menu is showing and cannot flip back and forth.
 */
function useMenuFits() {
  const header = useRef<HTMLDivElement>(null)
  const logo = useRef<HTMLImageElement>(null)
  const ruler = useRef<HTMLDivElement>(null)
  const actions = useRef<HTMLDivElement>(null)
  const [fits, setFits] = useState(true)
  // A layout effect, so that a narrow window never paints the full menu first.
  useLayoutEffect(() => {
    const parts = [header.current!, logo.current!, ruler.current!, actions.current!] as const
    const measure = () => {
      const [available, ...used] = parts.map((part) => part.offsetWidth)
      const needed = used.reduce((sum, width) => sum + width, 0)
      // Nothing measured (no layout at all) leaves the full menu.
      setFits(needed === 0 || needed + ROUNDING <= available!)
    }
    measure()
    // Also catches the logo loading, Lock now appearing and a change of language.
    const observer = new ResizeObserver(measure)
    parts.forEach((part) => observer.observe(part))
    return () => observer.disconnect()
  }, [])
  return { fits, header, logo, ruler, actions }
}

/**
 * The hidden copy that `useMenuFits` measures. Its side padding stands for the header's own padding
 * and the gaps around the menu; empty boxes of the icons' size, so that nothing in it is a second
 * link.
 */
function MenuRuler({ ref }: { ref: Ref<HTMLDivElement> }) {
  return (
    <Box
      pos="absolute"
      w={0}
      h={0}
      style={{ overflow: 'hidden', visibility: 'hidden' }}
      aria-hidden
    >
      <Group ref={ref} w="max-content" px="xl" gap="sm" wrap="nowrap" data-menu-ruler>
        <Group gap={MENU_GAP} wrap="nowrap">
          {NAV_ENTRIES.map(({ to }) => (
            <ActionIcon key={to} component="span" {...ICON_BUTTON} data-menu-entry />
          ))}
        </Group>
        <HealthBadge />
      </Group>
    </Box>
  )
}

export function Shell() {
  const { t } = useTranslation()
  const unauthorized = useUnauthorized()
  const scheme = useComputedColorScheme('light')
  const { fits, header, logo, ruler, actions } = useMenuFits()
  const narrow = !fits
  return (
    <AppShell header={{ height: 64 }} padding="md">
      <AppShell.Header>
        <MenuRuler ref={ruler} />
        <Group ref={header} h="100%" px="md" justify="space-between" wrap="nowrap">
          <Group gap={narrow ? 'sm' : 'lg'} wrap="nowrap">
            {narrow && <NarrowMenu />}
            <Image
              ref={logo}
              src={scheme === 'dark' ? logoDark : logoLight}
              alt={t('app.logoAlt')}
              h={52}
              w="auto"
            />
            {!narrow && (
              <Group component="nav" gap={MENU_GAP} wrap="nowrap">
                <IconMenu />
              </Group>
            )}
          </Group>
          <Group gap="sm" wrap="nowrap">
            {!narrow && <HealthBadge />}
            <Group ref={actions} gap="sm" wrap="nowrap">
              <LockButton />
              <SignOutButton />
              <ThemeToggle />
            </Group>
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
        <OldPasswordNotice />
        <RestorePendingNotice />
        <Outlet />
      </AppShell.Main>
    </AppShell>
  )
}
