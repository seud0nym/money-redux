import {
  Alert,
  Button,
  Checkbox,
  Group,
  Modal,
  PasswordInput,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useEffect, useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useLocation } from 'react-router-dom'
import { errorText } from '../api/errors'
import { markUnauthorized } from '../api/session'
import { SecretsBlockedNotice } from '../book/SecretsBlockedNotice'
import { Secret, useKnownBookState, useSecretsBlocked } from '../book/useBook'
import { shownBook } from '../api/whichBook'
import { NewPasswordFields, useNewPassword } from './NewPasswordFields'
import { SignInUnlockSettings } from './SignInUnlockSettings'
import {
  isUserGone,
  useBookPeople,
  useChangeBookPerson,
  useChangePassword,
  useChangeUsers,
  type BookPersonItem,
  type UserItem,
  useUsers,
} from './useSignIn'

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
  const bookState = useKnownBookState()
  const bookId = bookState?.id ?? shownBook() ?? null
  // Every change here needs one's own password typed again; the OIDC provider's never comes here.
  const hasPassword = bookState?.hasSignInPassword === true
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
      {bookId && (
        <BookPeople
          bookId={bookId}
          encrypted={bookState?.encrypted === true}
          hasPassword={hasPassword}
          blocked={blocked}
        />
      )}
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

function BookPeople({
  bookId,
  encrypted,
  hasPassword,
  blocked,
}: {
  bookId: string
  encrypted: boolean
  hasPassword: boolean
  blocked: boolean
}) {
  const { t } = useTranslation()
  const { data, error } = useBookPeople(bookId)
  const [adding, setAdding] = useState<BookPersonItem | null>(null)
  const [removing, setRemoving] = useState<BookPersonItem | null>(null)
  const canChange = !hasPassword || !blocked
  const { hash } = useLocation()
  const loaded = data !== undefined

  // A book that cannot be deleted because it is shared leads here.
  useEffect(() => {
    if (loaded && hash === '#people') document.getElementById('people')?.scrollIntoView?.()
  }, [loaded, hash])

  return (
    <Stack gap="sm" maw={420} id="people">
      <Title order={3}>{t('signIn.people.bookTitle')}</Title>
      {error && (
        <Alert color="red" role="alert">
          {errorText(t, error)}
        </Alert>
      )}
      {data?.people.map((person) => (
        <Group key={person.id} justify="space-between">
          <Text>
            {person.self ? t('signIn.people.bookSelf', { name: person.name }) : person.name}
          </Text>
          {data.people.length > 1 && canChange && (
            <Button
              variant="subtle"
              size="compact-sm"
              aria-label={t('signIn.people.removeBookLabel', { name: person.name })}
              onClick={() => setRemoving(person)}
            >
              {t('signIn.people.remove')}
            </Button>
          )}
        </Group>
      ))}
      {data?.people.length === 1 && <Text size="sm">{t('signIn.people.lastBookPerson')}</Text>}
      {data?.others.map((person) => (
        <Group key={person.id} justify="space-between">
          <Text>{person.name}</Text>
          {canChange ? (
            <Button
              variant="subtle"
              size="compact-sm"
              aria-label={t('signIn.people.addBookLabel', { name: person.name })}
              onClick={() => setAdding(person)}
            >
              {t('signIn.people.add')}
            </Button>
          ) : null}
        </Group>
      ))}
      {adding && (
        <ChangeBookPerson
          bookId={bookId}
          person={adding}
          remove={false}
          encrypted={encrypted}
          hasPassword={hasPassword}
          onClose={() => setAdding(null)}
        />
      )}
      {removing && (
        <ChangeBookPerson
          bookId={bookId}
          person={removing}
          remove
          encrypted={encrypted}
          hasPassword={hasPassword}
          onClose={() => setRemoving(null)}
        />
      )}
    </Stack>
  )
}

function ChangeBookPerson({
  bookId,
  person,
  remove,
  encrypted,
  hasPassword,
  onClose,
}: {
  bookId: string
  person: BookPersonItem
  remove: boolean
  encrypted: boolean
  hasPassword: boolean
  onClose: () => void
}) {
  const { t } = useTranslation()
  const change = useChangeBookPerson(bookId)
  const [own, setOwn] = useState('')
  const needsPassword = hasPassword

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (needsPassword && !own) return
    change.mutate(
      {
        person,
        remove,
        ownPassword: needsPassword ? new Secret(own) : undefined,
      },
      { onSuccess: onClose, onSettled: () => setOwn('') },
    )
  }

  return (
    <Modal
      opened
      onClose={onClose}
      title={
        remove
          ? t('signIn.people.removeBookTitle', { name: person.name })
          : t('signIn.people.addBookTitle', { name: person.name })
      }
      closeButtonProps={{ 'aria-label': t('signIn.people.cancel'), disabled: change.isPending }}
      closeOnEscape={!change.isPending}
      closeOnClickOutside={!change.isPending}
    >
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          <Text>
            {remove
              ? person.self
                ? t('signIn.people.removeBookSelf')
                : t('signIn.people.removeBookOther')
              : encrypted
                ? t('signIn.people.addEncrypted')
                : t('signIn.people.addBookExplain')}
          </Text>
          {change.error && (
            <Alert color="red" role="alert">
              {errorText(t, change.error)}
            </Alert>
          )}
          {needsPassword && <OwnPassword value={own} onChange={setOwn} />}
          <Group justify="flex-end">
            <Button variant="default" onClick={onClose} disabled={change.isPending}>
              {t('signIn.people.cancel')}
            </Button>
            <Button
              type="submit"
              color={remove ? 'red' : undefined}
              loading={change.isPending}
              disabled={needsPassword && !own}
            >
              {remove ? t('signIn.people.remove') : t('signIn.people.add')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  )
}

function AddPerson() {
  const { t } = useTranslation()
  const add = useChangeUsers()
  const bookState = useKnownBookState()
  const share = useChangeBookPerson(bookState?.id ?? shownBook() ?? null)
  const [name, setName] = useState('')
  const [own, setOwn] = useState('')
  const [shareBook, setShareBook] = useState(false)
  const password = useNewPassword()

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    // Another one added meanwhile would hide how sharing with this one goes.
    if (share.isPending || !name.trim() || !own || !password.value) return
    const submittedOwn = own
    // How sharing went for the last one added says nothing of this one.
    share.reset()
    add.mutate(
      { add: { name, password: new Secret(password.value) }, ownPassword: new Secret(own) },
      {
        onSuccess: (id) => {
          setName('')
          setShareBook(false)
          password.clear()
          if (shareBook) {
            share.mutate({
              // Without an id the server refuses, which shows: sharing is never skipped in silence.
              person: { id: id ?? '' },
              remove: false,
              ownPassword: new Secret(submittedOwn),
            })
          }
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
        {share.error && (
          <Alert color="red" role="alert">
            {errorText(t, share.error)}
          </Alert>
        )}
        {add.isSuccess && !share.isPending && (
          <Alert color="green">
            {share.isSuccess ? t('signIn.people.addedShared') : t('signIn.people.added')}
          </Alert>
        )}
        <TextInput
          label={t('signIn.name')}
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          autoComplete="off"
          spellCheck={false}
        />
        <NewPasswordFields fields={password} />
        <OwnPassword value={own} onChange={setOwn} />
        <Checkbox
          label={t('signIn.people.shareBook')}
          description={bookState?.encrypted ? t('signIn.people.shareEncrypted') : undefined}
          checked={shareBook}
          onChange={(e) => setShareBook(e.currentTarget.checked)}
        />
        <Button
          type="submit"
          loading={add.isPending || share.isPending}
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
