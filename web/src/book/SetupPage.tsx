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
import { shownBook } from '../api/whichBook'
import { ImportPage } from '../importer/ImportPage'
import { useImportInfo } from '../importer/useImport'
import { RestoreBackup } from './BackupSettings'
import { useChosenBook } from './ChosenPlace'
import { RecoveryKeyView } from './RecoveryKeyView'
import {
  type BookList,
  type IssuedKey,
  Secret,
  STRONG_PASSWORD_LENGTH,
  useBeginSetup,
  useBooks,
  useFinishSetup,
  useSecretsBlocked,
  useSetupPlain,
} from './useBook'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'

/**
 * The first screen when there is no book (docs/schema-design.md D18.9): a password, then the recovery
 * key, which must be confirmed by typing its last group back, then the book is made encrypted from its
 * first byte. *Continue without a password* makes a plain book after a confirmation that states the
 * risk. The recovery key is held in this component's state only.
 *
 * *Import from Microsoft Money* makes the book from a Money file instead (D18.10). An import that is
 * running, or has just failed, is shown whichever window started it.
 *
 * *Restore from a backup* puts the book in a full backup in place instead (D13).
 */
export function SetupPage({
  onImportUploading,
  onImportStarted,
}: {
  /** Whether this window's import is on its way to the server and not yet answered. */
  onImportUploading?: (uploading: boolean) => void
  /** With the token that claims the new book's recovery key; null for a book with no password. */
  onImportStarted?: (claimToken: string | null) => void
}) {
  const { t } = useTranslation()
  const [issued, setIssued] = useState<IssuedKey | null>(null)
  const blocked = useSecretsBlocked()
  const run = useImportInfo().data?.status?.state
  // Undefined until the user chooses: then the server's import decides.
  const [importing, setImporting] = useState<boolean | undefined>(undefined)
  const [restoring, setRestoring] = useState(false)
  const showImport = run === 'RUNNING' || (importing ?? run === 'FAILED')

  if (showImport && !issued && !blocked) {
    return (
      <ImportPage
        onUploading={onImportUploading}
        onStarted={onImportStarted}
        onBack={() => setImporting(false)}
      />
    )
  }
  if (restoring && !issued && !blocked) {
    return (
      <Stack gap="md" maw={560}>
        <Title order={1}>{t('book.backup.restoreTitle')}</Title>
        <RestoreBackup over="nothing" onBack={() => setRestoring(false)} />
      </Stack>
    )
  }
  return (
    <Stack gap="md" maw={560}>
      <Title order={1}>{issued ? t('book.setup.keyTitle') : t('book.setup.title')}</Title>
      {issued ? (
        <ConfirmKey issued={issued} onBack={() => setIssued(null)} />
      ) : (
        <ChoosePassword
          onKey={setIssued}
          onImport={() => setImporting(true)}
          onRestore={() => setRestoring(true)}
        />
      )}
    </Stack>
  )
}

function ChoosePassword({
  onKey,
  onImport,
  onRestore,
}: {
  onKey: (key: IssuedKey) => void
  onImport: () => void
  onRestore: () => void
}) {
  const { t } = useTranslation()
  const begin = useBeginSetup()
  const plain = useSetupPlain()
  const blocked = useSecretsBlocked()
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [tried, setTried] = useState(false)
  const [confirmPlain, setConfirmPlain] = useState(false)

  const mismatch = again.length > 0 && password !== again
  const weak = password.length > 0 && [...password].length < STRONG_PASSWORD_LENGTH

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setTried(true)
    if (!password || password !== again) return
    begin.mutate(new Secret(password), {
      onSuccess: (key) => {
        setPassword('')
        setAgain('')
        onKey(key)
        // The key now lives only in the parent's state, not in the mutation cache.
        begin.reset()
      },
    })
  }

  const err = begin.error ?? plain.error
  const busy = begin.isPending || plain.isPending
  if (blocked) {
    // In server mode over plain HTTP from the LAN, neither a password nor "no password" is taken
    // over this connection: the choice is made over HTTPS or on the server itself.
    return (
      <Stack gap="md">
        <Text>{t('book.setup.intro')}</Text>
        <SecretsBlockedNotice />
      </Stack>
    )
  }
  return (
    <>
      <form onSubmit={submit} noValidate autoComplete="off">
        <Stack gap="md">
          <Text>{t('book.setup.intro')}</Text>
          <Stack gap="xs">
            <Text>{t('book.setup.importIntro')}</Text>
            <Button
              variant="default"
              w="fit-content"
              onClick={onImport}
              disabled={begin.isPending || plain.isPending}
            >
              {t('book.setup.import')}
            </Button>
          </Stack>
          <Stack gap="xs">
            <Text>{t('book.setup.restoreIntro')}</Text>
            <Button
              variant="default"
              w="fit-content"
              onClick={onRestore}
              disabled={begin.isPending || plain.isPending}
            >
              {t('book.backup.restoreTitle')}
            </Button>
          </Stack>
          <Place disabled={busy} />
          {err && (
            <Alert color="red" role="alert">
              {errorText(t, err)}
            </Alert>
          )}
          <PasswordInput
            label={t('book.setup.password')}
            value={password}
            onChange={(e) => setPassword(e.currentTarget.value)}
            // The browser must not offer to save it (#250).
            autoComplete="new-password"
            description={weak ? t('book.setup.weak') : undefined}
            data-autofocus
          />
          <PasswordInput
            label={t('book.setup.confirm')}
            value={again}
            onChange={(e) => setAgain(e.currentTarget.value)}
            autoComplete="new-password"
            error={mismatch || (tried && password !== again) ? t('book.setup.mismatch') : undefined}
          />
          <Text size="sm">{t('book.lost')}</Text>
          <Group>
            <Button type="submit" loading={begin.isPending} disabled={!password}>
              {t('book.setup.continue')}
            </Button>
            <Button
              variant="subtle"
              onClick={() => setConfirmPlain(true)}
              disabled={begin.isPending}
            >
              {t('book.setup.plain')}
            </Button>
          </Group>
        </Stack>
      </form>
      <Modal
        opened={confirmPlain}
        onClose={() => setConfirmPlain(false)}
        title={t('book.setup.plainTitle')}
      >
        <Stack gap="md">
          <Text>{t('book.setup.plainRisk')}</Text>
          <Group justify="flex-end">
            <Button variant="default" onClick={() => setConfirmPlain(false)}>
              {t('book.setup.cancel')}
            </Button>
            <Button
              color="red"
              loading={plain.isPending}
              onClick={() => plain.mutate(undefined, { onSettled: () => setConfirmPlain(false) })}
            >
              {t('book.setup.plainConfirm')}
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  )
}

/**
 * Standalone: where the new book will be, with the way to keep it somewhere else, and to open one
 * there is already. On a server the app has the only place for books.
 */
function Place({ disabled }: { disabled: boolean }) {
  const { data } = useBooks()
  return data?.oneAtATime ? <PlaceChoice books={data} disabled={disabled} /> : null
}

function PlaceChoice({ books, disabled }: { books: BookList; disabled: boolean }) {
  const { t } = useTranslation()
  const [choose, dialog] = useChosenBook()
  // The book at the default place, listed before, whose file is gone: setup would make another.
  const missing = books.books.find((b) => b.id === shownBook() && b.state === 'MISSING')
  const folder = books.newBookFolder ?? missing?.folder
  // With other books this one can be given up, and the list has a button for it.
  const first = books.books.every((b) => b.state === 'NOT_MADE')
  return (
    <>
      {missing ? (
        <Stack gap="xs">
          <Text>{t('book.setup.missingIntro')}</Text>
          <Button
            variant="default"
            w="fit-content"
            disabled={disabled}
            onClick={() => choose({ what: 'find', book: missing })}
          >
            {t('book.setup.find')}
          </Button>
        </Stack>
      ) : (
        first && (
          <Stack gap="xs">
            <Text>{t('book.setup.fileIntro')}</Text>
            <Button
              variant="default"
              w="fit-content"
              disabled={disabled}
              onClick={() => choose({ what: 'open' })}
            >
              {t('book.list.file')}
            </Button>
          </Stack>
        )
      )}
      <Stack gap="xs">
        <Text style={{ overflowWrap: 'anywhere' }}>
          {folder ? t('book.setup.inFolder', { folder }) : t('book.setup.inAppFolder')}
        </Text>
        <Button
          variant="default"
          w="fit-content"
          disabled={disabled}
          onClick={() => choose({ what: 'make' })}
        >
          {t('book.setup.anotherFolder')}
        </Button>
      </Stack>
      {dialog}
    </>
  )
}

function ConfirmKey({ issued, onBack }: { issued: IssuedKey; onBack: () => void }) {
  const { t } = useTranslation()
  const finish = useFinishSetup()
  const [lastGroup, setLastGroup] = useState('')

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!lastGroup.trim()) return
    finish.mutate({ issuanceId: issued.issuanceId, lastGroup: lastGroup.trim() })
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="md">
        <Text>{t('book.setup.keyIntro')}</Text>
        <RecoveryKeyView recoveryKey={issued.recoveryKey} />
        <Text size="sm">{t('book.lost')}</Text>
        {finish.error && (
          <Alert color="red" role="alert">
            {errorText(t, finish.error)}
          </Alert>
        )}
        <TextInput
          label={t('book.setup.lastGroup')}
          value={lastGroup}
          onChange={(e) => setLastGroup(e.currentTarget.value)}
          autoComplete="off"
          spellCheck={false}
          maxLength={9}
          w={220}
        />
        <Group>
          <Button type="submit" loading={finish.isPending} disabled={!lastGroup.trim()}>
            {t('book.setup.finish')}
          </Button>
          <Button variant="subtle" onClick={onBack} disabled={finish.isPending}>
            {t('book.setup.back')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
