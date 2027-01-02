import {
  Alert,
  Button,
  Checkbox,
  Code,
  CopyButton,
  FileInput,
  Group,
  List,
  Loader,
  PasswordInput,
  Stack,
  Table,
  Text,
  Title,
} from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ReadFailed } from '../app/ReadFailed'
import { errorText } from '../api/errors'
import { shownBook } from '../api/whichBook'
import { EncryptBook, RekeyDoneNotice } from '../book/EncryptionSettings'
import { SecretsBlockedNotice } from '../book/SecretsBlockedNotice'
import { Secret, useKnownBookState, useSecretsBlocked } from '../book/useBook'
import { useFormatLocale } from '../settings/FormatSettings'
import {
  BookProtection,
  chosenProtection,
  DEFAULT_PROTECTION,
  type ProtectionDraft,
} from './BookProtection'
import { NewBookFields, useNewBookDraft } from './NewBookFields'
import { type ImportStatus, useImportInfo, useStartImport } from './useImport'

/** The accounts made only here, which a re-import leaves alone: one may be Money's under another name. */
function AppAccounts({ names = [] }: { names?: string[] }) {
  const { t } = useTranslation()
  if (names.length === 0) return null
  return (
    <>
      <Text>{t('import.appAccounts')}</Text>
      <List aria-label={t('import.appAccounts')}>
        {names.map((name) => (
          <List.Item key={name}>{name}</List.Item>
        ))}
      </List>
    </>
  )
}

/**
 * What a refused re-import would remove, and the box that lets the next one do it. Without
 * `onConfirm`, for a window that may not import, there is no box.
 */
function Removal({
  removal,
  confirmed = false,
  onConfirm,
  disabled = false,
}: {
  removal: NonNullable<ImportStatus['removal']>
  confirmed?: boolean
  onConfirm?: (confirmed: boolean) => void
  disabled?: boolean
}) {
  const { t } = useTranslation()
  const number = new Intl.NumberFormat(useFormatLocale())
  return (
    <Alert color="yellow" title={t('import.removal.title')}>
      <Stack gap="xs">
        <Text>{t('import.removal.intro')}</Text>
        <Table aria-label={t('import.removal.title')}>
          <Table.Tbody>
            {Object.entries(removal.rows ?? {}).map(([table, n]) => (
              <Table.Tr key={table}>
                <Table.Td>{t(`import.table.${table}`, { defaultValue: table })}</Table.Td>
                <Table.Td ta="right">{number.format(n)}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
        {removal.unfinishedStatements ? (
          <Text>{t('import.removal.unfinished', { count: removal.unfinishedStatements })}</Text>
        ) : null}
        <AppAccounts names={removal.appAccounts} />
        <Text>{t('import.unchanged')}</Text>
        {onConfirm && (
          <>
            <Checkbox
              label={t('import.removal.confirm', { count: removal.total })}
              checked={confirmed}
              onChange={(e) => onConfirm(e.currentTarget.checked)}
              disabled={disabled}
            />
            <Text>{t('import.removal.again')}</Text>
          </>
        )}
      </Stack>
    </Alert>
  )
}

/**
 * The runs whose offer to encrypt was turned down in this window, by book, restores of it and run: the same run can
 * be read again as a new object, after the server was out of reach.
 */
const declined = new Set<string>()

/**
 * Offers to encrypt a plain book that an import with a Money password wrote to (D18.10). A window
 * that may not send a password is not offered it: the page says why (D18.5).
 */
function EncryptOffer({ result }: { result: NonNullable<ImportStatus['result']> }) {
  const { t } = useTranslation()
  const book = useKnownBookState()
  const blocked = useSecretsBlocked()
  // A restore can bring back an older book, whose next import reuses a run id.
  const run = `${shownBook()}/${book?.replacements ?? 0}/${result.importRunId}`
  const [choice, setChoice] = useState<{ run: string; now: 'accepted' | 'declined' } | null>(null)
  const now = choice?.run === run ? choice.now : declined.has(run) ? 'declined' : null
  if (!result.moneyPassword || blocked || book?.encrypted !== false || now === 'declined') {
    return null
  }
  const decline = () => {
    declined.add(run)
    setChoice({ run, now: 'declined' })
  }
  if (now === 'accepted') {
    return (
      <Stack maw={480}>
        <EncryptBook onCancel={decline} />
      </Stack>
    )
  }
  return (
    <Alert color="blue" title={t('import.encrypt.title')}>
      <Stack gap="xs">
        <Text size="sm">{t('import.encrypt.offer')}</Text>
        <Group>
          <Button onClick={() => setChoice({ run, now: 'accepted' })}>
            {t('import.encrypt.accept')}
          </Button>
          <Button variant="subtle" onClick={decline}>
            {t('import.encrypt.decline')}
          </Button>
        </Group>
      </Stack>
    </Alert>
  )
}

function Result({ result }: { result: NonNullable<ImportStatus['result']> }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const number = new Intl.NumberFormat(locale)
  const counts = Object.entries(result.counts ?? {}).filter(([, n]) => n > 0)
  const synced = Object.entries(result.synced ?? {}).filter(([, a]) =>
    Object.values(a).some((n) => n > 0),
  )
  return (
    <Stack gap="sm">
      <Alert
        color="green"
        title={t(result.reimport ? 'import.done.reimport' : 'import.done.first')}
      >
        {t(result.checksPassed ? 'import.checks.passed' : 'import.checks.failed')}
      </Alert>
      <EncryptOffer result={result} />
      {result.reimport && (
        <Text>
          {t('import.replacedAppEdits', {
            count: result.replacedAppEdits,
            formatParams: { count: { locale } },
          })}
        </Text>
      )}
      <AppAccounts names={result.appAccounts} />
      {result.identityAdopted && <Text>{t('import.identityAdopted')}</Text>}
      <Title order={2} size="h4">
        {t('import.counts')}
      </Title>
      <Table aria-label={t('import.counts')}>
        <Table.Tbody>
          {counts.map(([name, n]) => (
            <Table.Tr key={name}>
              <Table.Td>{t(`import.count.${name}`, { defaultValue: name })}</Table.Td>
              <Table.Td ta="right">{number.format(n)}</Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      {result.reimport && synced.length > 0 && (
        <>
          <Title order={2} size="h4">
            {t('import.synced')}
          </Title>
          <Table aria-label={t('import.synced')}>
            <Table.Tbody>
              {synced.map(([table, actions]) => (
                <Table.Tr key={table}>
                  <Table.Td>{t(`import.table.${table}`, { defaultValue: table })}</Table.Td>
                  <Table.Td>
                    {Object.entries(actions)
                      .filter(([, n]) => n > 0)
                      .map(([action, n]) =>
                        t(`import.action.${action}`, {
                          count: n,
                          formatParams: { count: { locale } },
                        }),
                      )
                      .join(', ')}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </>
      )}
    </Stack>
  )
}

/**
 * Imports a Money file into the open book, or, on the setup screen, makes the book from it.
 *
 * @param onUploading from setup: see {@link useStartImport}
 * @param onStarted from setup: called when the import starts, with the token that claims the new
 *   book's recovery key (null for a book with no password)
 * @param onBack from setup: back to setting up an empty book
 */
export function ImportPage({
  onUploading,
  onStarted,
  onBack,
}: {
  onUploading?: (uploading: boolean) => void
  onStarted?: (claimToken: string | null) => void
  onBack?: () => void
}) {
  const { t } = useTranslation()
  const info = useImportInfo()
  const start = useStartImport({ onUploading, onStarted })
  const book = useKnownBookState()
  const blocked = useSecretsBlocked()
  const [file, setFile] = useState<File | null>(null)
  const [password, setPassword] = useState('')
  const [confirmOwnFile, setConfirmOwnFile] = useState(false)
  const [confirmOlder, setConfirmOlder] = useState(false)
  // The refusal confirmed, not its number: a later one has to be confirmed again, also with the
  // same number, as it may not be for the same entries.
  const [confirmedRemoval, setConfirmedRemoval] = useState<ImportStatus['removal'] | null>(null)
  const bookDraft = useNewBookDraft(info.data?.defaultBaseCurrency)
  const [protection, setProtection] = useState<ProtectionDraft>(DEFAULT_PROTECTION)

  if (info.isPending) {
    return <Loader aria-label={t('import.loading')} />
  }
  // A later read that fails keeps the form, with the file and password chosen.
  if (!info.data) {
    return <Alert color="red">{t('import.failed')}</Alert>
  }
  // The generated types mark every object property optional; the server always sends these.
  const marker = info.data.marker ?? { accountName: '', accountNumber: '' }
  const status: ImportStatus = info.data.status ?? { runNumber: 0, state: 'IDLE' }
  const running = status.state === 'RUNNING' || start.isPending
  const removal = (status.state === 'FAILED' && status.removal) || null
  const removalConfirmed = removal !== null && removal === confirmedRemoval
  // A new book (no book yet) is made by its first import, which needs its base currency and name.
  const newBook = info.data.newBook === true
  // There is no book file either: this import makes it, protected as chosen here.
  const chooseProtection = info.data.chooseProtection === true
  const ready =
    (!newBook || bookDraft.chosen !== null) &&
    (!chooseProtection || chosenProtection(protection, password) !== null)

  const back = onBack && (
    <Button variant="subtle" onClick={onBack} disabled={running}>
      {t('import.back')}
    </Button>
  )

  return (
    <Stack>
      <Title order={1}>{t('import.title')}</Title>
      {/* What the last read said, a refused re-import's removals among it, may no longer be so: no
          import is sent until it is read again. */}
      {info.isError && (
        <ReadFailed message={t('import.failed')} onRetry={() => void info.refetch()} />
      )}
      {/* Encrypting takes the app off the screen: what came of it is told when it is back. */}
      <RekeyDoneNotice encryptionOnly />

      <Stack gap="xs" component="section" aria-label={t('import.marker.title')}>
        <Title order={2} size="h4">
          {t('import.marker.title')}
        </Title>
        <Text>{t('import.marker.intro')}</Text>
        <Text>
          {t('import.marker.name')} <Code>{marker.accountName}</Code>
        </Text>
        <Group gap="xs">
          <Text>{t('import.marker.number')}</Text>
          <Code data-testid="marker-number">{marker.accountNumber}</Code>
          <CopyButton value={marker.accountNumber ?? ''}>
            {({ copied, copy }) => (
              <Button size="compact-sm" variant="default" onClick={copy}>
                {t(copied ? 'import.marker.copied' : 'import.marker.copy')}
              </Button>
            )}
          </CopyButton>
        </Group>
        <Text c="dimmed">{t('import.marker.optional')}</Text>
      </Stack>

      {blocked ? (
        // The server refuses every import from this window, with a password or without.
        <Stack gap="sm" maw={480} align="flex-start">
          <SecretsBlockedNotice />
          {removal && <Removal removal={removal} />}
          {back}
        </Stack>
      ) : (
        <form
          onSubmit={(e) => {
            e.preventDefault()
            if (!file || !ready || running) return
            const request = {
              file,
              password: new Secret(password),
              confirmOwnFile,
              confirmOlder,
              confirmRemovals: removalConfirmed ? (removal.total ?? null) : null,
              newBook: newBook ? (bookDraft.chosen ?? undefined) : undefined,
              protection: chooseProtection
                ? (chosenProtection(protection, password) ?? undefined)
                : undefined,
            }
            // For one import only.
            setConfirmedRemoval(null)
            start.mutate(request, {
              onSuccess: () => {
                // The server has them now: no password stays in the page. The choice does.
                setPassword('')
                setProtection((chosen) => ({ ...chosen, password: '', again: '' }))
              },
            })
          }}
        >
          <Stack gap="sm" maw={480}>
            {newBook && (
              <Stack gap="xs" component="section" aria-label={t('import.newBook.title')}>
                <Title order={2} size="h4">
                  {t('import.newBook.title')}
                </Title>
                <Text>{t('import.newBook.intro')}</Text>
                <NewBookFields
                  draft={bookDraft}
                  currencies={info.data.baseCurrencies ?? []}
                  disabled={running}
                />
              </Stack>
            )}
            {!newBook && !chooseProtection && <Text>{t('import.reimportNotice')}</Text>}
            <FileInput
              label={t('import.file')}
              accept=".mny,.mbf"
              value={file}
              onChange={(f) => {
                setFile(f)
                // The confirmations are for the file they were given for.
                setConfirmOwnFile(false)
                setConfirmOlder(false)
                setConfirmedRemoval(null)
              }}
              disabled={running}
            />
            <PasswordInput
              label={t('import.password')}
              value={password}
              onChange={(e) => setPassword(e.currentTarget.value)}
              autoComplete="new-password"
              description={
                !chooseProtection && book?.encrypted ? t('import.bookPasswordKept') : undefined
              }
              disabled={running}
            />
            {chooseProtection ? (
              // Once the run has it, the passwords it shows the choice by are gone from the page.
              status.state !== 'RUNNING' && (
                <BookProtection
                  draft={protection}
                  onChange={setProtection}
                  moneyPassword={password}
                  disabled={running}
                />
              )
            ) : (
              <>
                <Checkbox
                  label={t('import.confirmOwnFile')}
                  checked={confirmOwnFile}
                  onChange={(e) => setConfirmOwnFile(e.currentTarget.checked)}
                  disabled={running}
                />
                <Checkbox
                  label={t('import.confirmOlder')}
                  checked={confirmOlder}
                  onChange={(e) => setConfirmOlder(e.currentTarget.checked)}
                  disabled={running}
                />
                {removal && (
                  <Removal
                    removal={removal}
                    confirmed={removalConfirmed}
                    onConfirm={(yes) => setConfirmedRemoval(yes ? removal : null)}
                    disabled={running}
                  />
                )}
              </>
            )}
            <Group>
              <Button type="submit" disabled={!file || !ready || running || info.isError}>
                {t('import.start')}
              </Button>
              {back}
            </Group>
          </Stack>
        </form>
      )}

      {start.isError && <Alert color="red">{errorText(t, start.error)}</Alert>}

      {running && (
        <Group role="status">
          <Loader size="sm" />
          <Text>{t(`import.step.${status.step ?? 'EXTRACTING'}`)}</Text>
        </Group>
      )}

      {status.state === 'FAILED' && !removal && (
        <Alert color="red" title={t('import.failedTitle')}>
          {t(`import.reason.${status.reason}`, {
            defaultValue: t('import.reason.OTHER', { code: status.reason }),
          })}
          {status.mnyId != null && <Text>{t('import.mnyId', { id: status.mnyId })}</Text>}
          <Text>{t(chooseProtection ? 'import.noBookMade' : 'import.unchanged')}</Text>
        </Alert>
      )}

      {status.state === 'DONE' && status.result && <Result result={status.result} />}
    </Stack>
  )
}
