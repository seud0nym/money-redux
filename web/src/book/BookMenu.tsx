import { ActionIcon, Alert, Menu, Modal, Text, Tooltip } from '@mantine/core'
import { useDisclosure } from '@mantine/hooks'
import { IconBook2, IconBooks, IconX } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { shownBook } from '../api/whichBook'
import { ICON, ICON_BUTTON, TOOLTIP_EVENTS } from '../app/iconButton'
import classes from '../app/Shell.module.css'
import { useAskUnsaved } from '../app/useAskUnsaved'
import { BookChoice } from './BooksPage'
import { useBooks, useCloseBook, useKnownBookState } from './useBook'

/**
 * The header's menu of the book in use: its name, the way to another, and closing it, with what that
 * does. In standalone a book is closed in every window; on a server only for whoever closes it, and
 * *Lock now* is what closes it for everyone.
 */
export function BookMenu() {
  const { t } = useTranslation()
  const state = useKnownBookState()
  const books = useBooks()
  const close = useCloseBook()
  const [choosing, choice] = useDisclosure(false)
  const [ask, question] = useAskUnsaved()

  const name = books.data?.books?.find((b) => b.id === shownBook())?.name
  const label = name ? t('book.menu.named', { name }) : t('book.menu.unnamed')
  // Only server mode is used signed in.
  const closes = !state?.signedIn
    ? t('book.menu.closesEverywhere')
    : state.encrypted
      ? t('book.menu.closesHereNotLock')
      : t('book.menu.closesHere')
  return (
    <>
      <Menu position="bottom-end" width={300}>
        <Tooltip
          label={label}
          events={TOOLTIP_EVENTS}
          // A name can be long, without a space in it.
          multiline
          maw={280}
          style={{ overflowWrap: 'anywhere' }}
        >
          {/* Two components that each take the button as their child. */}
          <span>
            <Menu.Target>
              <ActionIcon
                {...ICON_BUTTON}
                className={classes.icon}
                aria-label={label}
                loading={close.isPending}
              >
                <IconBook2 {...ICON} />
              </ActionIcon>
            </Menu.Target>
          </span>
        </Tooltip>
        <Menu.Dropdown>
          <Menu.Label>
            <Text fw={600} c="var(--mantine-color-text)" style={{ overflowWrap: 'anywhere' }}>
              {name ?? t('book.menu.unnamed')}
            </Text>
          </Menu.Label>
          <Menu.Item leftSection={<IconBooks {...ICON} />} onClick={choice.open}>
            {t('book.menu.another')}
            <Text size="xs" c="dimmed">
              {t('book.menu.anotherHint')}
            </Text>
          </Menu.Item>
          <Menu.Item leftSection={<IconX {...ICON} />} onClick={() => ask(() => close.mutate())}>
            {t('book.menu.close')}
            <Text size="xs" c="dimmed">
              {closes}
            </Text>
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
      <Modal
        opened={choosing}
        onClose={choice.close}
        title={t('book.list.title')}
        closeButtonProps={{ 'aria-label': t('book.menu.dismiss') }}
      >
        <BookChoice inBook onKeep={choice.close} />
      </Modal>
      <Modal
        opened={close.isError}
        onClose={close.reset}
        title={t('book.menu.closeFailed')}
        closeButtonProps={{ 'aria-label': t('book.menu.dismiss') }}
      >
        <Alert color="red" role="alert">
          {close.error && errorText(t, close.error)}
        </Alert>
      </Modal>
      {question}
    </>
  )
}
