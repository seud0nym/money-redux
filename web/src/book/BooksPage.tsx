import { Alert, Button, Group, Loader, Stack, Text, Title } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { type BookItem, useBooks, useShowBook } from './useBook'

/** States in which there is nothing for a window to show, unless opening the book works now. */
const NOT_OPENED = new Set<BookItem['state']>(['IN_USE', 'UNREADABLE'])

/**
 * The list of books, while this window shows none; on a server, those that whoever is signed in may
 * open. Each is shown with its state, and a button to open it. A
 * book without a name yet is one that is locked and has not been unlocked since the list was made,
 * or one that is still to be made.
 */
export function BooksPage() {
  const { t } = useTranslation()
  const { data, error, isPending } = useBooks()
  const show = useShowBook()

  const open = (book: BookItem) =>
    show.mutate({ id: book.id, open: data?.oneAtATime === true && book.id !== data.current })

  const failure = show.error ?? error
  return (
    <Stack gap="md">
      <Title order={1}>{t('book.list.title')}</Title>
      {data?.books.length === 0 ? (
        <Text>{t('book.list.none')}</Text>
      ) : (
        <Text>{t('book.list.intro')}</Text>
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
              </div>
              <Button
                variant="light"
                aria-label={t('book.list.openNamed', { name })}
                disabled={blocked || (show.isPending && show.variables.id !== book.id)}
                loading={show.isPending && show.variables.id === book.id}
                onClick={() => open(book)}
              >
                {t('book.list.open')}
              </Button>
            </Group>
          )
        })}
      </Stack>
    </Stack>
  )
}
