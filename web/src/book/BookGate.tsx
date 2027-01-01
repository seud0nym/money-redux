import { Alert, Button, Center, Group, Loader, Stack, Text } from '@mantine/core'
import { type QueryClient, QueryClientProvider, useQueryClient } from '@tanstack/react-query'
import { Fragment, useCallback, useEffect, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useNavigate } from 'react-router-dom'
import { errorText } from '../api/errors'
import { createQueryClient } from '../api/queryClient'
import { onBookLocked } from '../api/session'
import { useBookTurn } from '../api/whichBook'
import { Frame } from '../app/Frame'
import { useImportEvents } from '../importer/useImport'
import { BooksPage } from './BooksPage'
import { ClaimRecoveryKeyPage } from './ClaimRecoveryKeyPage'
import { DamagedBookPage } from './DamagedBookPage'
import { PlainCopyLeftNotice } from './EncryptionSettings'
import { NewBookPage } from './NewBookPage'
import { NewPasswordPage } from './NewPasswordPage'
import { ReopenPage } from './ReopenPage'
import { SetupPage } from './SetupPage'
import { StillUnlockedNotice } from './StillUnlockedNotice'
import { UnlockPage } from './UnlockPage'
import { WhichBook } from './WhichBook'
import { BOOK_STATE_KEY, type BookStatus, noteOldPasswordKept, useBookState } from './useBook'

/** A recovery key this window sent, until a new password is set with it or the step is skipped. */
type Recovery = {
  key: string
  /** The state number of the opening it made; absent until the unlock has answered. */
  stateNumber?: number
}

/**
 * The gate of the book this window shows. Each time the window turns to another, everything starts
 * afresh, with a query client of its own, as at a sign-in: nothing that the last book's screens held
 * or left under way can reach the next one's.
 */
export function BookGate({
  children,
  stillUnlocked = false,
}: {
  children: ReactNode
  stillUnlocked?: boolean
}) {
  const first = useQueryClient()
  const turn = useBookTurn()
  const [clients, setClients] = useState<{ now: QueryClient; last?: QueryClient }>({ now: first })
  const [shownTurn, setShownTurn] = useState(turn)
  if (turn !== shownTurn) {
    setShownTurn(turn)
    setClients({ now: createQueryClient(), last: clients.now })
  }
  const { now, last } = clients
  useEffect(() => last?.clear(), [last])
  // The client this began with is its owner's to clear. The others go with the gate, as the session
  // ends, so that no save still waiting its turn is sent as the next person's.
  useEffect(() => {
    if (now === first) return
    return () => now.clear()
  }, [now, first])
  return (
    <QueryClientProvider client={now}>
      <ShownBook
        key={shownTurn.count}
        // Of the book the app was launched onto, not of one picked since.
        stillUnlocked={stillUnlocked && !shownTurn.chosen}
      >
        {children}
      </ShownBook>
    </QueryClientProvider>
  )
}

/**
 * Shows the screen the book's state calls for (docs/schema-design.md D18.4, D18.9): setup when there
 * is no book, the unlock screen while it is locked (or, for a plain book that did not reopen, a
 * retry), a restore while it is too damaged to open (D13),
 * and the app only once it is unlocked. When this
 * window's import made the book, its recovery key is confirmed first (D18.10); the token that claims
 * it is held in this component's state only. It holds the app's WebSocket in every state, so the
 * standalone server counts this window, and the state follows changes made in any window (Lock now,
 * an unlock elsewhere). Without that socket for a while, it cannot tell whether an open book was
 * locked, and shows none of it until it can. When this window opened the book with its recovery
 * key, a new password is asked for first (D18.3); the key is held in this component's state only.
 * A new book that has no name or base currency yet is asked for them before the app is shown.
 * A book that is not open is not shown at all, but the list of books is. A window the server marked as launched onto a book still unlocked says so, over the app (D18.4).
 */
function ShownBook({ children, stillUnlocked }: { children: ReactNode; stillUnlocked: boolean }) {
  const { t } = useTranslation()
  const client = useQueryClient()
  const outOfReach = useImportEvents()
  useEffect(
    () => onBookLocked(() => void client.invalidateQueries({ queryKey: BOOK_STATE_KEY })),
    [client],
  )
  const navigate = useNavigate()
  const { data, isPending, isFetching, error, refetch } = useBookState(
    () => void navigate('/', { replace: true }),
  )
  const [claimToken, setClaimToken] = useState<string | null>(null)
  const [uploading, setUploading] = useState(false)
  const claimed = useCallback(() => setClaimToken(null), [])
  const [recovery, setRecovery] = useState<Recovery | null>(null)
  // The notice of a launch onto an unlocked book, with the opening it was first true of.
  const [notice, setNotice] = useState<{ opening?: string } | null>(stillUnlocked ? {} : null)
  const closeNotice = useCallback(() => setNotice(null), [])
  const recovered = useCallback(() => setRecovery(null), [])
  const recoveryStarted = useCallback((key: string, keyFileUnusable: boolean) => {
    setRecovery({ key })
    // Kept by the mutation cache with the unlock, so it must not close over the key.
    return (status?: BookStatus) => {
      if (!status) return setRecovery(null)
      const stateNumber = status.stateNumber ?? 0
      noteOldPasswordKept({
        stateNumber,
        passwordChanges: status.passwordChanges ?? 0,
        keyFileUnusable,
      })
      setRecovery((sent) => sent && { ...sent, stateNumber })
    }
  }, [])
  // The book has closed since: the key goes, and the next opening asks for nothing.
  if (recovery?.stateNumber !== undefined && (data?.stateNumber ?? 0) > recovery.stateNumber) {
    setRecovery(null)
  }
  const importStarted = (token: string | null) => {
    setClaimToken(token)
    // Where the app opens once the book is made: the import's result.
    void navigate('/import', { replace: true })
  }

  // Another book, after a restore, starts from fresh screens, whatever this window heard of it; so
  // does a book that was locked and unlocked again, which has another state number.
  const opening = `${data?.replacements ?? 0}/${data?.stateNumber ?? 0}`
  // It is true of the first state the window sees only: once the book has been closed, a password
  // has been asked for.
  if (notice && data) {
    if (data.state !== 'UNLOCKED' || !data.encrypted) setNotice(null)
    else if (notice.opening === undefined) setNotice({ opening })
    else if (notice.opening !== opening) setNotice(null)
  }
  const loader = (
    <Center h="50vh">
      <Loader aria-label={t('book.loading')} />
    </Center>
  )

  // Until the state route says whether this window may send a secret, the screens that ask for one
  // wait, rather than show a form (or a refusal) that may be wrong.
  if (isPending || (data?.secretsAllowed === undefined && isFetching)) return loader
  if (error || !data) {
    return (
      <Frame>
        <Alert color="red" title={t('book.stateFailed')}>
          <Group gap="sm">
            <Text>{errorText(t, error)}</Text>
            <Button variant="subtle" size="compact-sm" onClick={() => void refetch()}>
              {t('book.retry')}
            </Button>
          </Group>
        </Alert>
      </Frame>
    )
  }
  switch (data.state) {
    case 'NO_BOOK':
      return (
        <Frame>
          <WhichBook />
          <SetupPage onImportUploading={setUploading} onImportStarted={importStarted} />
        </Frame>
      )
    case 'CLOSED':
      return (
        <Frame>
          <BooksPage />
        </Frame>
      )
    case 'LOCKED':
      return (
        <Frame>
          <WhichBook />
          <Stack gap="md">
            <PlainCopyLeftNotice />
            {data.encrypted ? <UnlockPage onRecovery={recoveryStarted} /> : <ReopenPage />}
          </Stack>
        </Frame>
      )
    case 'DAMAGED':
      return (
        <Frame>
          <WhichBook />
          <DamagedBookPage />
        </Frame>
      )
    case 'REKEYING':
      return (
        <Frame>
          <Group>
            <Loader size="sm" />
            <Text>{t('book.rekeying')}</Text>
          </Group>
        </Frame>
      )
    default:
      if (outOfReach) return loader
      if (claimToken && data.recoveryKeyPending) {
        return (
          <Frame key={opening}>
            <ClaimRecoveryKeyPage claimToken={claimToken} onDone={claimed} />
          </Frame>
        )
      }
      if (uploading && data.recoveryKeyPending) {
        // A quick import can make the book before the upload's answer brings the token.
        return (
          <Frame>
            <Loader aria-label={t('book.claim.loading')} />
          </Frame>
        )
      }
      // The socket can say the book is open before the unlock that opened it has answered.
      if (recovery && recovery.stateNumber === undefined) return loader
      if (recovery && recovery.stateNumber === (data.stateNumber ?? 0)) {
        return (
          <Frame key={opening}>
            <NewPasswordPage recoveryKey={recovery.key} onDone={recovered} />
          </Frame>
        )
      }
      if (data.newBook) {
        return (
          <Frame key={opening}>
            <WhichBook />
            <NewBookPage onImportStarted={importStarted} />
          </Frame>
        )
      }
      return (
        <>
          <Fragment key={opening}>{children}</Fragment>
          {notice && <StillUnlockedNotice onClose={closeNotice} />}
        </>
      )
  }
}
