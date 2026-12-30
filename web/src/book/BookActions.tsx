import {
  ActionIcon,
  Alert,
  Button,
  Group,
  Loader,
  Menu,
  Modal,
  PasswordInput,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { IconDots } from '@tabler/icons-react'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useLocation, useNavigate } from 'react-router-dom'
import { ApiError, errorText } from '../api/errors'
import { shownBook } from '../api/whichBook'
import { ICON } from '../app/iconButton'
import { useAskUnsaved } from '../app/useAskUnsaved'
import { useFormatLocale } from '../settings/FormatSettings'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'
import {
  type BookItem,
  Secret,
  useBookDeletion,
  useBooks,
  useDeleteBook,
  useForgetBook,
  useKnownBookState,
  useRenameBook,
  useShowBook,
} from './useBook'

type Action = 'rename' | 'delete' | 'forget'
type Chosen = { action: Action; book: BookItem; standalone: boolean }
type Actions = {
  chosen: Chosen | undefined
  choose: (chosen: Chosen) => void
  close: () => void
}

/** Which book is being renamed, deleted or taken off the list, if any. */
export function useBookActions(): Actions {
  const [chosen, choose] = useState<Chosen>()
  return { chosen, choose, close: () => choose(undefined) }
}

/** A book that is still to be made, or that this server does not serve, has nothing to do to it. */
function actionable(book: BookItem) {
  return book.state !== 'NOT_MADE' && book.state !== 'NOT_SERVED'
}

/**
 * The menu of one book in the list.
 *
 * @param renamable whether it is the open book of this window: only that one can be renamed
 */
export function BookActionsMenu({
  book,
  standalone,
  renamable,
  onChoose,
}: {
  book: BookItem
  standalone: boolean
  renamable: boolean
  onChoose: Actions['choose']
}) {
  const { t } = useTranslation()
  if (!actionable(book)) return null
  const choose = (action: Action) => onChoose({ action, book, standalone })
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <ActionIcon
          variant="subtle"
          color="gray"
          size="lg"
          aria-label={t('book.actions.label', { name: book.name ?? t('book.list.noName') })}
        >
          <IconDots {...ICON} />
        </ActionIcon>
      </Menu.Target>
      <Menu.Dropdown>
        {renamable && (
          <Menu.Item onClick={() => choose('rename')}>{t('book.actions.rename')}</Menu.Item>
        )}
        {standalone && (
          <Menu.Item onClick={() => choose('forget')}>{t('book.actions.forget')}</Menu.Item>
        )}
        <Menu.Item color="red" onClick={() => choose('delete')}>
          {t('book.actions.delete')}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  )
}

/**
 * The dialog of the action chosen.
 *
 * @param onLeave called when the dialog leads on to a page, so that whatever is over it can close
 */
export function BookActions({ actions, onLeave }: { actions: Actions; onLeave?: () => void }) {
  const { chosen, close } = actions
  const { data } = useBooks()
  if (!chosen) return null
  const { action, standalone } = chosen
  // As the list has it now: another window may have renamed it. Gone from the list, as chosen.
  const book = data?.books?.find((b) => b.id === chosen.book.id) ?? chosen.book
  if (action === 'rename') return <RenameBook book={book} onClose={close} />
  if (action === 'forget') return <ForgetBook book={book} onClose={close} />
  return <DeleteBook book={book} standalone={standalone} onClose={close} onLeave={onLeave} />
}

/** Settings → This book: the same actions, for the open book. */
export function BookSettings() {
  return useKnownBookState() && shownBook() ? <ThisBook /> : null
}

function ThisBook() {
  const { t } = useTranslation()
  const { data } = useBooks()
  const actions = useBookActions()
  const book = data?.books?.find((b) => b.id === shownBook())
  if (!data || !book) return null
  const choose = (action: Action) => actions.choose({ action, book, standalone: data.oneAtATime })
  return (
    <Stack gap="sm" maw={560}>
      <Title order={2}>{t('book.actions.title')}</Title>
      <Text fw={600} style={{ overflowWrap: 'anywhere' }}>
        {book.name ?? t('book.list.noName')}
      </Text>
      <Group gap="xs">
        <Button variant="default" onClick={() => choose('rename')}>
          {t('book.actions.rename')}
        </Button>
        {data.oneAtATime && (
          <Button variant="default" onClick={() => choose('forget')}>
            {t('book.actions.forget')}
          </Button>
        )}
        <Button variant="light" color="red" onClick={() => choose('delete')}>
          {t('book.actions.delete')}
        </Button>
      </Group>
      <BookActions actions={actions} />
    </Stack>
  )
}

/** A dialog that stays while what it sent is on its way: closing would hide how it went. */
function Dialog({
  title,
  busy,
  onClose,
  children,
}: {
  title: string
  busy: boolean
  onClose: () => void
  children: React.ReactNode
}) {
  const { t } = useTranslation()
  return (
    <Modal
      opened
      onClose={onClose}
      title={title}
      closeButtonProps={{ 'aria-label': t('book.actions.cancel'), disabled: busy }}
      closeOnEscape={!busy}
      closeOnClickOutside={!busy}
      styles={{ title: { overflowWrap: 'anywhere' } }}
    >
      {children}
    </Modal>
  )
}

function Buttons({
  onClose,
  busy,
  disabled,
  danger = false,
  submit,
}: {
  onClose: () => void
  busy: boolean
  disabled: boolean
  danger?: boolean
  submit: string
}) {
  const { t } = useTranslation()
  return (
    <Group justify="flex-end">
      <Button variant="default" onClick={onClose} disabled={busy}>
        {t('book.actions.cancel')}
      </Button>
      <Button type="submit" color={danger ? 'red' : undefined} loading={busy} disabled={disabled}>
        {submit}
      </Button>
    </Group>
  )
}

function Failure({ error }: { error: unknown }) {
  const { t } = useTranslation()
  return error ? (
    <Alert color="red" role="alert">
      {errorText(t, error)}
    </Alert>
  ) : null
}

/** The server's limit on a book's name. */
const NAME_MAX = 100

function RenameBook({ book, onClose }: { book: BookItem; onClose: () => void }) {
  const { t } = useTranslation()
  const rename = useRenameBook()
  const [name, setName] = useState(book.name ?? '')
  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!name.trim()) return
    rename.mutate(name, { onSuccess: onClose })
  }
  return (
    <Dialog title={t('book.rename.title')} busy={rename.isPending} onClose={onClose}>
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          <Failure error={rename.error} />
          <TextInput
            label={t('book.rename.name')}
            description={t('book.rename.notice')}
            value={name}
            // By code points, as the server counts: maxLength would count an emoji as two.
            onChange={(e) => setName([...e.currentTarget.value].slice(0, NAME_MAX).join(''))}
            data-autofocus
          />
          <Buttons
            onClose={onClose}
            busy={rename.isPending}
            disabled={!name.trim()}
            submit={t('book.rename.submit')}
          />
        </Stack>
      </form>
    </Dialog>
  )
}

function ForgetBook({ book, onClose }: { book: BookItem; onClose: () => void }) {
  const { t } = useTranslation()
  const forget = useForgetBook()
  const [ask, question] = useAskUnsaved()
  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    const send = () => forget.mutate({ id: book.id }, { onSuccess: onClose })
    // Only the book shown can have something typed into it.
    if (book.id === shownBook()) ask(send)
    else send()
  }
  return (
    <Dialog
      title={t('book.forget.title', { name: book.name ?? t('book.list.noName') })}
      busy={forget.isPending}
      onClose={onClose}
    >
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          <Failure error={forget.error} />
          <Text>{t('book.forget.body')}</Text>
          <Buttons
            onClose={onClose}
            busy={forget.isPending}
            disabled={false}
            submit={t('book.forget.submit')}
          />
        </Stack>
      </form>
      {question}
    </Dialog>
  )
}

/** Letters with accents can be typed in two ways that look the same. */
const plain = (name: string) => name.trim().normalize('NFC')

const isShared = (error: unknown) => error instanceof ApiError && error.code === 'BOOK_SHARED'

function DeleteBook({
  book,
  standalone,
  onClose,
  onLeave,
}: {
  book: BookItem
  standalone: boolean
  onClose: () => void
  onLeave?: () => void
}) {
  const { t } = useTranslation()
  const check = useBookDeletion(book.id)
  const remove = useDeleteBook()
  const show = useShowBook()
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const [ask, question] = useAskUnsaved()
  const [name, setName] = useState('')
  const [password, setPassword] = useState('')
  const locale = useFormatLocale()

  const info = check.data
  // The list has no name for a book that was locked ever since it was made; the server then asks
  // for none.
  const named = book.name ?? undefined
  const ready =
    info !== undefined &&
    info.secretsAllowed === true &&
    (named === undefined || plain(name) === plain(named)) &&
    (!info.passwordNeeded || password !== '')

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!ready || remove.isPending) return
    remove.mutate(
      {
        id: book.id,
        name: named === undefined ? undefined : name,
        password: info.passwordNeeded ? new Secret(password) : undefined,
      },
      {
        onSuccess: onClose,
        onSettled: () => setPassword(''),
        // Such as one encrypted since this asked: ask again, for the password field.
        onError: (e) => {
          if (e instanceof ApiError && e.code === 'BOOK_PASSWORD_NEEDED') void check.refetch()
        },
      },
    )
  }

  // The people of a book are on its own Settings page.
  const people = () => {
    const to = '/settings#people'
    const leave = () => {
      onClose()
      onLeave?.()
    }
    if (book.id !== shownBook()) {
      ask(() => show.mutate({ id: book.id, open: false, to }, { onSuccess: leave }))
      return
    }
    const go = () => {
      leave()
      void navigate(to)
    }
    // Already there: nothing on the page is lost.
    if (pathname === '/settings') go()
    else ask(go)
  }

  const error = remove.error ?? check.error
  return (
    <Dialog
      title={t('book.delete.title', { name: book.name ?? t('book.list.noName') })}
      busy={remove.isPending}
      onClose={onClose}
    >
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          <Failure error={error} />
          {isShared(error) && (
            <Button variant="light" w="fit-content" loading={show.isPending} onClick={people}>
              {t('book.delete.shared')}
            </Button>
          )}
          {check.isPending && <Loader aria-label={t('book.delete.loading')} />}
          {info && !isShared(error) && (
            <>
              <Text>{t('book.delete.gone')}</Text>
              <Text>{t('book.delete.backups')}</Text>
              <Text>
                {t('book.delete.setAside', {
                  count: info.setAside ?? 0,
                  number: new Intl.NumberFormat(locale).format(info.setAside ?? 0),
                })}
              </Text>
              {!info.passwordNeeded && <Text>{t('book.delete.residue')}</Text>}
              {!info.secretsAllowed ? (
                <SecretsBlockedNotice />
              ) : (
                <>
                  {named !== undefined && (
                    <TextInput
                      label={t('book.delete.typeName', { name: named })}
                      value={name}
                      onChange={(e) => setName(e.currentTarget.value)}
                      autoComplete="off"
                      spellCheck={false}
                      styles={{ label: { overflowWrap: 'anywhere' } }}
                    />
                  )}
                  {info.passwordNeeded && (
                    <PasswordInput
                      label={
                        standalone ? t('book.delete.password') : t('book.delete.serverPassword')
                      }
                      value={password}
                      onChange={(e) => setPassword(e.currentTarget.value)}
                      autoComplete="current-password"
                    />
                  )}
                </>
              )}
            </>
          )}
          <Buttons
            onClose={onClose}
            busy={remove.isPending}
            disabled={!ready || isShared(error)}
            danger
            submit={t('book.delete.submit')}
          />
        </Stack>
      </form>
      {question}
    </Dialog>
  )
}
