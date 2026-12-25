import {
  Alert,
  Button,
  Group,
  Modal,
  PasswordInput,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { markUnauthorized } from '../api/session'
import { SecretsBlockedNotice } from '../book/SecretsBlockedNotice'
import { Secret, useKnownBookState, useSecretsBlocked } from '../book/useBook'
import { NewPasswordFields, useNewPassword } from './NewPasswordFields'
import { SignInUnlockSettings } from './SignInUnlockSettings'
import { isUserGone, useChangePassword, useChangeUsers, type UserItem, useUsers } from './useSignIn'

/**
 * Settings → People, in server mode: who can sign in, adding someone, removing someone and changing
 * one's own password, each after the person signed in has typed their current password; and whether
 * that password unlocks the book. Someone who signed in through the OIDC provider has no password
 * here, so they see only who has.
 */
export function PeopleSettings() {
  return useKnownBookState()?.signedIn ? <People /> : null
}

function People() {
  const { t } = useTranslation()
  const { data, error } = useUsers()
  const users = data?.users
  const blocked = useSecretsBlocked()
  // Every change here needs one's own password typed again; the OIDC provider's never comes here.
  const hasPassword = useKnownBookState()?.hasSignInPassword === true
  const [removing, setRemoving] = useState<UserItem | null>(null)
  const [changing, setChanging] = useState(false)
  const [changed, setChanged] = useState(false)
  return (
    <Stack gap="md" maw={560}>
      <Title order={2}>{t('signIn.people.title')}</Title>
      <Text>{t('signIn.people.intro')}</Text>
      {data?.oidc && <Text>{t('signIn.people.oidc')}</Text>}
      {error && (
        <Alert color="red" role="alert">
          {errorText(t, error)}
        </Alert>
      )}
      {users?.map((user) => (
        <Group key={user.id} justify="space-between" maw={420}>
          <Text>{user.self ? t('signIn.people.self', { name: user.name }) : user.name}</Text>
          {hasPassword && !blocked && (
            <Group gap="xs">
              {user.self && (
                <Button
                  variant="subtle"
                  size="compact-sm"
                  onClick={() => {
                    setChanged(false)
                    setChanging(true)
                  }}
                >
                  {t('signIn.people.changePassword')}
                </Button>
              )}
              {users.length > 1 && (
                <Button
                  variant="subtle"
                  size="compact-sm"
                  aria-label={t('signIn.people.removeLabel', { name: user.name })}
                  onClick={() => setRemoving(user)}
                >
                  {t('signIn.people.remove')}
                </Button>
              )}
            </Group>
          )}
        </Group>
      ))}
      {changed && <Alert color="green">{t('signIn.people.changed')}</Alert>}
      {data?.unsynced && (
        <Alert color="yellow" role="alert">
          {t('signIn.people.unsynced')}
        </Alert>
      )}
      {!hasPassword ? (
        <Text>{t('signIn.people.noPassword')}</Text>
      ) : blocked ? (
        <SecretsBlockedNotice />
      ) : (
        <>
          <SignInUnlockSettings />
          <AddPerson />
        </>
      )}
      {removing && <RemovePerson user={removing} onClose={() => setRemoving(null)} />}
      {changing && (
        <ChangePassword
          onClose={() => setChanging(false)}
          onChanged={() => {
            setChanging(false)
            setChanged(true)
          }}
        />
      )}
    </Stack>
  )
}

function AddPerson() {
  const { t } = useTranslation()
  const add = useChangeUsers()
  const [name, setName] = useState('')
  const [own, setOwn] = useState('')
  const password = useNewPassword()

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!name.trim() || !own || !password.value) return
    add.mutate(
      { add: { name, password: new Secret(password.value) }, ownPassword: new Secret(own) },
      {
        onSuccess: () => {
          setName('')
          password.clear()
        },
        onSettled: () => setOwn(''),
      },
    )
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm" maw={420}>
        <Title order={3}>{t('signIn.people.addTitle')}</Title>
        {add.error && (
          <Alert color="red" role="alert">
            {errorText(t, add.error)}
          </Alert>
        )}
        {add.isSuccess && <Alert color="green">{t('signIn.people.added')}</Alert>}
        <TextInput
          label={t('signIn.name')}
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          autoComplete="off"
          spellCheck={false}
        />
        <NewPasswordFields fields={password} />
        <OwnPassword value={own} onChange={setOwn} />
        <Button
          type="submit"
          loading={add.isPending}
          disabled={!name.trim() || !own || !password.value}
          w="fit-content"
        >
          {t('signIn.people.add')}
        </Button>
      </Stack>
    </form>
  )
}

function RemovePerson({ user, onClose }: { user: UserItem; onClose: () => void }) {
  const { t } = useTranslation()
  const remove = useChangeUsers()
  const [own, setOwn] = useState('')
  // Trying again would be refused again: the list behind, read again, has whoever is there now.
  const gone = isUserGone(remove.error)
  const close = gone ? t('signIn.people.close') : t('signIn.people.cancel')

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!own) return
    remove.mutate(
      { remove: user, ownPassword: new Secret(own) },
      {
        // Without an account the session is over: nothing it showed may stay.
        onSuccess: user.self ? markUnauthorized : onClose,
        onSettled: () => setOwn(''),
      },
    )
  }

  return (
    <Modal
      opened
      onClose={onClose}
      title={t('signIn.people.removeTitle', { name: user.name })}
      closeButtonProps={{ 'aria-label': close }}
    >
      <form onSubmit={submit} noValidate autoComplete="off">
        <Stack gap="md">
          {!gone && (
            <Text>
              {user.self ? t('signIn.people.removeSelf') : t('signIn.people.removeOther')}
            </Text>
          )}
          {remove.error && (
            <Alert color="red" role="alert">
              {errorText(t, remove.error)}
            </Alert>
          )}
          {!gone && <OwnPassword value={own} onChange={setOwn} />}
          <Group justify="flex-end">
            <Button variant="default" onClick={onClose}>
              {close}
            </Button>
            {!gone && (
              <Button type="submit" color="red" loading={remove.isPending} disabled={!own}>
                {t('signIn.people.remove')}
              </Button>
            )}
          </Group>
        </Stack>
      </form>
    </Modal>
  )
}

function ChangePassword({ onClose, onChanged }: { onClose: () => void; onChanged: () => void }) {
  const { t } = useTranslation()
  const change = useChangePassword()
  const [own, setOwn] = useState('')
  const password = useNewPassword()

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!own || !password.value) return
    change.mutate(
      { password: new Secret(password.value), ownPassword: new Secret(own) },
      // What was typed for the new one stays after a refusal: it is the current one that is wrong.
      { onSuccess: onChanged, onSettled: () => setOwn('') },
    )
  }

  // Closing would not stop a change already sent, and would hide how it went.
  return (
    <Modal
      opened
      onClose={onClose}
      title={t('signIn.people.changeTitle')}
      closeButtonProps={{ 'aria-label': t('signIn.people.cancel'), disabled: change.isPending }}
      closeOnEscape={!change.isPending}
      closeOnClickOutside={!change.isPending}
    >
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          <Text>{t('signIn.people.changeIntro')}</Text>
          {change.error && (
            <Alert color="red" role="alert">
              {errorText(t, change.error)}
            </Alert>
          )}
          <PasswordInput
            label={t('signIn.people.currentPassword')}
            value={own}
            onChange={(e) => setOwn(e.currentTarget.value)}
            autoComplete="current-password"
          />
          <NewPasswordFields fields={password} />
          <Group justify="flex-end">
            <Button variant="default" onClick={onClose} disabled={change.isPending}>
              {t('signIn.people.cancel')}
            </Button>
            <Button type="submit" loading={change.isPending} disabled={!own || !password.value}>
              {t('signIn.people.change')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  )
}

function OwnPassword({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const { t } = useTranslation()
  return (
    <PasswordInput
      label={t('signIn.people.ownPassword')}
      value={value}
      onChange={(e) => onChange(e.currentTarget.value)}
      autoComplete="current-password"
    />
  )
}
