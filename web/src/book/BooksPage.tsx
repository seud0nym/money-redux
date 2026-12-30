import { Alert, Badge, Button, Group, Loader, Stack, Text, TextInput, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { shownBook } from '../api/whichBook'
import { useAskUnsaved } from '../app/useAskUnsaved'
import { BookActions, BookActionsMenu, useBookActions } from './BookActions'
import { useChosenBook } from './ChosenPlace'
import { Secret, setDeletionPending, useDeletionPending } from './useBook'
import { useOpenBooksWithCode } from '../signin/useSignIn'
import { type BookItem, useAddBook, useBooks, useShowBook } from './useBook'

/** States in which there is nothing for a window to show, unless opening the book works now. */
const NOT_OPENED = new Set<BookItem['state']>(['IN_USE', 'UNREADABLE'])

/** The list of books, while this window shows none. */
export function BooksPage() {
  const { t } = useTranslation()
  return (
    <Stack gap="md">
      <Title order={1}>{t('book.list.title')}</Title>
      <BookChoice />
    </Stack>
  )
}

/**
 * The books, each with its state and a button to open it, and a button to make another; in standalone
 * also one to open a book from anywhere on this computer, and to look for one that is missing; on a server,
 * those that whoever is signed in may open. A
 * book without a name yet is one that is locked and has not been unlocked since the list was made,
 * or one that is still to be made.
 *
 * @param inBook whether the window shows a book meanwhile: the list says which, and what opening
 *   another does to it
 * @param onKeep called when the user would rather keep what they have typed in that book, or goes
 *     on to a page of it
 */
export function BookChoice({ inBook = false, onKeep }: { inBook?: boolean; onKeep?: () => void }) {
  const { t } = useTranslation()
  const { data, error, isPending } = useBooks({ poll: true })
  const show = useShowBook()
  const add = useAddBook()
  const openCode = useOpenBooksWithCode()
  const [code, setCode] = useState('')
  const [ask, question] = useAskUnsaved(onKeep)
  const busy = show.isPending || add.isPending
  const actions = useBookActions()
  const pending = useDeletionPending()
  const [choosePlace, placeDialog] = useChosenBook()

  const open = (book: BookItem) => {
    add.reset()
    show.mutate({ id: book.id, open: data?.oneAtATime === true && book.id !== data.current })
  }
  const make = () => {
    show.reset()
    add.mutate()
  }
  const submitCode = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!code) return
    openCode.mutate(new Secret(code), { onSuccess: () => setCode('') })
  }

  const failure = show.error ?? add.error ?? error
  return (
    <Stack gap="md">
      {pending && (
        <Alert
          color="yellow"
          role="alert"
          withCloseButton
          closeButtonLabel={t('book.menu.dismiss')}
          onClose={() => setDeletionPending(false)}
        >
          {t('errors.BOOK_DELETE_PENDING')}
        </Alert>
      )}
      {data?.books.length === 0 ? (
        <Text>{data.oneAtATime ? t('book.list.noneLeft') : t('book.list.none')}</Text>
      ) : (
        <Text>{t('book.list.intro')}</Text>
      )}
      {inBook && data && (
        <Text size="sm">
          {data.oneAtATime ? t('book.list.switchesEverywhere') : t('book.list.switchesHere')}
        </Text>
      )}
      {data?.codeNeeded && !data.oneAtATime && (
        <form onSubmit={submitCode} noValidate>
          <Stack gap="sm" maw={420}>
            <Text>{t('book.list.codeNeeded')}</Text>
            {openCode.error && (
              <Alert color="red" role="alert">
                {errorText(t, openCode.error)}
              </Alert>
            )}
            <TextInput
              label={t('book.list.code')}
              value={code}
              onChange={(event) => setCode(event.currentTarget.value)}
              autoCapitalize="characters"
              spellCheck={false}
            />
            <Button type="submit" w="fit-content" loading={openCode.isPending} disabled={!code}>
              {t('book.list.codeSubmit')}
            </Button>
          </Stack>
        </form>
      )}
      {failure && (
        <Alert color="red" role="alert">
          {errorText(t, failure)}
        </Alert>
      )}
      {isPending && <Loader aria-label={t('book.list.loading')} />}
      <Stack component="ul" gap="sm" p={0} m={0} style={{ listStyle: 'none' }}>
        {data?.books.map((book) => {
          const name = book.name ?? t('book.list.noName')
          const blocked =
            book.state === 'NOT_SERVED' || (!data.oneAtATime && NOT_OPENED.has(book.state))
          return (
            <Group component="li" key={book.id} justify="space-between" wrap="nowrap">
              <div>
                <Text fw={600} style={{ overflowWrap: 'anywhere' }}>
                  {name}
                </Text>
                <Text size="sm" c="dimmed">
                  {t(`book.list.state.${book.state}`)}
                </Text>
                {book.folder && (
                  <Text size="sm" c="dimmed" style={{ overflowWrap: 'anywhere' }}>
                    {book.folder}
                  </Text>
                )}
              </div>
              <Group gap="xs" wrap="nowrap" flex="none">
                {inBook && book.id === shownBook() ? (
                  <Badge color="gray" variant="light" flex="none">
                    {t('book.list.shown')}
                  </Badge>
                ) : data.oneAtATime && book.state === 'MISSING' ? (
                  <Button
                    variant="light"
                    flex="none"
                    aria-label={t('book.list.findNamed', { name })}
                    disabled={busy}
                    onClick={() => ask(() => choosePlace({ what: 'find', book }))}
                  >
                    {t('book.list.find')}
                  </Button>
                ) : (
                  <Button
                    variant="light"
                    flex="none"
                    aria-label={t('book.list.openNamed', { name })}
                    disabled={blocked || (busy && show.variables?.id !== book.id)}
                    loading={show.isPending && show.variables.id === book.id}
                    onClick={() => ask(() => open(book))}
                  >
                    {t('book.list.open')}
                  </Button>
                )}
                <BookActionsMenu
                  book={book}
                  standalone={data.oneAtATime}
                  renamable={inBook && book.id === shownBook() && book.state === 'OPEN'}
                  onChoose={actions.choose}
                />
              </Group>
            </Group>
          )
        })}
      </Stack>
      <Stack gap="xs">
        <Text size="sm">{t('book.list.newIntro')}</Text>
        <Button
          variant="default"
          w="fit-content"
          loading={add.isPending}
          disabled={show.isPending}
          onClick={() => ask(make)}
        >
          {t('book.list.new')}
        </Button>
      </Stack>
      {data?.oneAtATime && (
        <Stack gap="xs">
          <Text size="sm">{t('book.list.fileIntro')}</Text>
          <Button
            variant="default"
            w="fit-content"
            disabled={busy}
            onClick={() => ask(() => choosePlace({ what: 'open' }))}
          >
            {t('book.list.file')}
          </Button>
        </Stack>
      )}
      {question}
      {placeDialog}
      <BookActions actions={actions} onLeave={onKeep} />
    </Stack>
  )
}
