import { Alert, Button, Group, Loader, Modal, Stack, Text } from '@mantine/core'
import { type ReactNode, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { type FileChoice, type PlaceWanted, useChoosePlace, useChosenPlace } from './useBook'

/**
 * Standalone: lets the user choose a book's file, or a folder for a new book, in the system's own
 * dialog, and then opens or begins the book there. While that dialog is open this window says so; it
 * warns of a folder that is a bad place for a book, and lets the user go on.
 *
 * @returns the function to call with what is wanted, and the dialog to put on the page
 */
export function useChosenBook(): [(wanted: PlaceWanted) => void, ReactNode] {
  const { t } = useTranslation()
  const [wanted, setWanted] = useState<PlaceWanted>()
  /** What was chosen, once it is; the user may still be asked about it. */
  const [choice, setChoice] = useState<FileChoice>()
  // Aborted once the answer no longer matters, which also closes a dialog that is still open.
  const asking = useRef<AbortController>(undefined)
  const choose = useChoosePlace()
  const use = useChosenPlace()
  useEffect(() => () => asking.current?.abort(), [])

  const close = () => {
    asking.current?.abort()
    setWanted(undefined)
    setChoice(undefined)
    choose.reset()
    use.reset()
  }
  const start = (next: PlaceWanted) => {
    asking.current?.abort()
    const mine = new AbortController()
    asking.current = mine
    setWanted(next)
    setChoice(undefined)
    use.reset()
    const asked = { wanted: next, signal: mine.signal }
    choose.mutate(asked, {
      onSuccess: (chosen) => {
        if (mine.signal.aborted) return
        if (chosen.state !== 'CHOSEN') return close()
        setChoice(chosen)
        if (!chosen.risk) use.mutate({ wanted: next, choice: chosen.id })
      },
    })
  }
  const send = (withoutKeyFile?: boolean) => {
    if (wanted && choice) use.mutate({ wanted, choice: choice.id, withoutKeyFile })
  }

  const code = use.error instanceof ApiError ? use.error.code : undefined
  const error = use.error ?? choose.error
  const warns = choice?.risk && use.isIdle
  const busy = choose.isPending || use.isPending || (use.isSuccess && wanted !== undefined)

  const title = () => {
    if (code === 'BOOK_FILE_NO_KEYS') return t('book.choose.noKeysTitle')
    if (error) return t('book.choose.failedTitle')
    if (choice?.risk) return t('book.choose.riskTitle')
    if (wanted?.what === 'make') return t('book.choose.folderTitle')
    if (wanted?.what === 'find') {
      return t('book.choose.findTitle', { name: wanted.book.name ?? t('book.list.noName') })
    }
    return t('book.choose.fileTitle')
  }

  return [
    start,
    <Modal
      key="chosen-place"
      opened={wanted !== undefined}
      onClose={close}
      title={title()}
      closeButtonProps={{ 'aria-label': t('book.choose.close'), disabled: use.isPending }}
      closeOnEscape={!use.isPending}
      closeOnClickOutside={!busy}
      styles={{ title: { overflowWrap: 'anywhere' } }}
    >
      <Stack gap="md">
        {choose.isPending && (
          <Group wrap="nowrap">
            <Loader size="sm" aria-label={t('book.choose.waiting')} />
            <Text>
              {wanted?.what === 'make' ? t('book.choose.folderHint') : t('book.choose.fileHint')}
            </Text>
          </Group>
        )}
        {error && code !== 'BOOK_FILE_NO_KEYS' && (
          <Alert color="red" role="alert">
            {errorText(t, error)}
          </Alert>
        )}
        {code === 'BOOK_FILE_NO_KEYS' && <Text>{t('book.choose.noKeys')}</Text>}
        {warns && (
          <>
            <Text>
              {choice.risk === 'NETWORK' ? t('book.choose.network') : t('book.choose.synced')}
            </Text>
            <Text>{t('book.choose.riskAdvice')}</Text>
          </>
        )}
        {choice?.folder && (
          <Text size="sm" c="dimmed" style={{ overflowWrap: 'anywhere' }}>
            {t('book.choose.folder', { folder: choice.folder })}
          </Text>
        )}
        <Group justify="flex-end">
          {choose.isPending ? (
            <Button variant="default" onClick={close}>
              {t('book.choose.stop')}
            </Button>
          ) : (
            <Button variant="default" disabled={busy} onClick={() => wanted && start(wanted)}>
              {/* Without a choice there was no dialog: nothing was chosen that could be another. */}
              {choice ? t('book.choose.another') : t('book.choose.again')}
            </Button>
          )}
          {warns && <Button onClick={() => send()}>{t('book.choose.useAnyway')}</Button>}
          {use.isPending && <Button loading>{t('book.choose.opening')}</Button>}
          {code === 'BOOK_FILE_NO_KEYS' && (
            <Button onClick={() => send(true)}>{t('book.choose.withRecoveryKey')}</Button>
          )}
          {(code === 'BOOK_FILE_IN_USE' || code === 'BOOK_BUSY') && (
            <Button onClick={() => send(use.variables?.withoutKeyFile)}>
              {t('book.choose.again')}
            </Button>
          )}
        </Group>
      </Stack>
    </Modal>,
  ]
}
