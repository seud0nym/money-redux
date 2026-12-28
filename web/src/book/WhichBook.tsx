import { Alert, Button, Group, Stack, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { shownBook, turnToBook } from '../api/whichBook'
import { useBooks, useGiveUpBook, useKnownBookState } from './useBook'

/**
 * Over the screens of a book that is not open yet (setup, unlock, damaged): which book it is, and
 * the way back to the list. A further book that is still being made is in no list, and going back
 * gives it up. The very first book has no list to go back to.
 */
export function WhichBook() {
  const { t } = useTranslation()
  const state = useKnownBookState()?.state
  const { data } = useBooks()
  const giveUp = useGiveUpBook()
  const id = shownBook()
  if (!data || !id) return null

  const listed = data.books.find((b) => b.id === id)
  if (listed) {
    if (state === 'NO_BOOK' && data.books.length === 1) return null
    return (
      <Group justify="space-between" wrap="nowrap">
        <Text fw={600} style={{ overflowWrap: 'anywhere' }}>
          {listed.name ?? t('book.list.noName')}
        </Text>
        <Button
          variant="default"
          size="xs"
          flex="none"
          // Nothing is closed: the window only shows the list.
          onClick={() => turnToBook(null, true)}
        >
          {t('book.list.title')}
        </Button>
      </Group>
    )
  }
  return (
    <Stack gap="xs">
      <Group justify="space-between" wrap="nowrap">
        <Text fw={600}>{t('book.list.new')}</Text>
        <Button
          variant="default"
          size="xs"
          flex="none"
          loading={giveUp.isPending}
          onClick={() => giveUp.mutate(id)}
        >
          {t('book.giveUp')}
        </Button>
      </Group>
      {giveUp.error && (
        <Alert color="red" role="alert">
          {errorText(t, giveUp.error)}
        </Alert>
      )}
    </Stack>
  )
}
