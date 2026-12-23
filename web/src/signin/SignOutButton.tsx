import { ActionIcon, Tooltip } from '@mantine/core'
import { IconLogout } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { ICON, ICON_BUTTON, TOOLTIP_EVENTS } from '../app/iconButton'
import classes from '../app/Shell.module.css'
import { useKnownBookState } from '../book/useBook'
import { useSignOut } from './useSignIn'

/** Sign out: in server mode, where signing in is needed; for every window of this browser. */
export function SignOutButton() {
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
