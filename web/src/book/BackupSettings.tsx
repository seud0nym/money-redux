import {
  Alert,
  Button,
  Checkbox,
  FileInput,
  Group,
  PasswordInput,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { NewPassword } from './EncryptionSettings'
import { SecretsBlockedNotice } from './SecretsBlockedNotice'
import {
  type CopyKind,
  type RestoreOver,
  useBookPasswordAsked,
  useMakeCopy,
  useRestore,
} from './useBackup'
import {
  Secret,
  setRekeyDone,
  useBookChangeBusy,
  useKnownBookState,
  useMachineKeyBusy,
  useRekeyDone,
} from './useBook'

/** A key file that is gone or unusable; the server names the first without a reason off loopback. */
const KEY_FILE = new Set(['BOOK_KEY_FILE_MISSING', 'BOOK_KEY_FILE_INVALID', 'UNLOCK_FAILED'])

const codeOf = (error: unknown) => (error instanceof ApiError ? error.code : undefined)

/**
 * Settings → Backup (docs/schema-design.md D13, D18.7): a full backup with its own password, an
 * export as JSON with its own, and restoring either over the open book. Passwords and keys are held in component state only.
 */
export function BackupSettings() {
  const { t } = useTranslation()
  const data = useKnownBookState()
  const [exporting, setExporting] = useState(false)
  const [restoring, setRestoring] = useState(false)
  if (data?.state !== 'UNLOCKED') return null
  return (
    <Stack gap="md" maw={560} id="backup">
      <Title order={2}>{t('book.backup.title')}</Title>
      <RestoreDoneNotice />
      {data.secretsAllowed !== true ? (
        <SecretsBlockedNotice />
      ) : (
        <>
          <MakeCopy kind="backup" encrypted={data.encrypted === true} />
          {exporting ? (
            <MakeCopy
              kind="export"
              encrypted={data.encrypted === true}
              onBack={() => setExporting(false)}
            />
          ) : (
            <Stack gap="sm">
              <Title order={3}>{t('book.export.makeTitle')}</Title>
              <Button variant="default" w="fit-content" onClick={() => setExporting(true)}>
                {t('book.export.makeTitle')}
              </Button>
            </Stack>
          )}
          <Stack gap="sm">
            <Title order={3}>{t('book.backup.restoreTitle')}</Title>
            {restoring ? (
              <RestoreBackup over="open" onBack={() => setRestoring(false)} />
            ) : (
              <Button variant="default" w="fit-content" onClick={() => setRestoring(true)}>
                {t('book.backup.restoreTitle')}
              </Button>
            )}
          </Stack>
        </>
      )}
    </Stack>
  )
}

/** What came of the last restore, reported after the screen shown meanwhile gave the app back. */
function RestoreDoneNotice() {
  const { t } = useTranslation()
  const done = useRekeyDone()
  if (done !== 'restored' && done !== 'restoreFailed') return null
  const failed = done === 'restoreFailed'
  return (
    <Alert
      color={failed ? 'red' : 'green'}
      role={failed ? 'alert' : 'status'}
      withCloseButton
      closeButtonLabel={t('book.backup.hide')}
      onClose={() => setRekeyDone(null)}
    >
      {failed ? t('errors.RESTORE_FAILED') : t('book.backup.restored')}
    </Alert>
  )
}

/**
 * *Your backup is restored, but…* above every page: the restore's form is gone by then, and on a new
 * machine it was not in Settings.
 */
export function RestorePendingNotice() {
  const { t } = useTranslation()
  if (useRekeyDone() !== 'restorePending') return null
  return (
    <Alert color="yellow" role="alert" mb="md">
      {t('errors.RESTORE_KEY_FILE_PENDING')}
    </Alert>
  )
}

/** What the server's reasons for making no export say, where its own texts are about a backup. */
const EXPORT_ERRORS = {
  BACKUP_FAILED: 'book.export.failed',
  BACKUP_TOO_LARGE: 'book.export.tooLarge',
  BACKUP_PASSWORD_UNCHECKED: 'book.export.unchecked',
} as const

/** Back up or export this book: the file's own password twice, then the file. */
function MakeCopy({
  kind,
  encrypted,
  onBack,
}: {
  kind: CopyKind
  encrypted: boolean
  onBack?: () => void
}) {
  const { t } = useTranslation()
  const make = useMakeCopy(kind)
  const busy = useBookChangeBusy()
  const asked = useBookPasswordAsked()
  const [bookPassword, setBookPassword] = useState('')
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [tried, setTried] = useState(false)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setTried(true)
    if (!password || password !== again || (asked && !bookPassword) || busy) return
    const typed = {
      filePassword: new Secret(password),
      password: asked ? new Secret(bookPassword) : undefined,
    }
    make.mutate(typed, {
      onSettled: () => setBookPassword(''),
      onSuccess: () => {
        setPassword('')
        setAgain('')
        setTried(false)
      },
    })
  }

  const message = () => {
    const code = codeOf(make.error) ?? ''
    if (asked && code === 'UNLOCK_FAILED') return t(`book.${kind}.ownPasswordWrong`)
    if (kind === 'export' && code in EXPORT_ERRORS) {
      return t(EXPORT_ERRORS[code as keyof typeof EXPORT_ERRORS])
    }
    return KEY_FILE.has(code) ? t(`book.${kind}.keyFile`) : errorText(t, make.error)
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        <Title order={3}>{t(`book.${kind}.makeTitle`)}</Title>
        <Text size="sm">{t(`book.${kind}.makeIntro`)}</Text>
        <Text size="sm">
          {encrypted ? t(`book.${kind}.inside`) : t(`book.${kind}.insidePlain`)}
        </Text>
        <Text size="sm">
          {encrypted ? t(`book.${kind}.strength`) : t(`book.${kind}.strengthPlain`)}
        </Text>
        {make.error && (
          <Alert color="red" role="alert">
            {message()}
          </Alert>
        )}
        {make.isSuccess && (
          <Alert color="green" role="status">
            {t(`book.${kind}.made`)}
          </Alert>
        )}
        {asked && (
          <OwnPassword value={bookPassword} onChange={setBookPassword} disabled={make.isPending} />
        )}
        <NewPassword
          password={password}
          again={again}
          onPassword={setPassword}
          onAgain={setAgain}
          tried={tried}
          labels={{ password: t(`book.${kind}.password`), again: t(`book.${kind}.passwordAgain`) }}
          disabled={make.isPending}
        />
        <Text size="sm">{t(`book.${kind}.lost`)}</Text>
        <Group>
          <Button
            type="submit"
            loading={make.isPending}
            disabled={!password || (asked && !bookPassword) || busy}
          >
            {t(`book.${kind}.make`)}
          </Button>
          {onBack && (
            <Button variant="subtle" onClick={onBack} disabled={make.isPending}>
              {t('book.backup.back')}
            </Button>
          )}
        </Group>
      </Stack>
    </form>
  )
}

/** The password of the open book, typed again. */
function OwnPassword({
  value,
  onChange,
  disabled,
}: {
  value: string
  onChange: (value: string) => void
  disabled: boolean
}) {
  const { t } = useTranslation()
  return (
    <PasswordInput
      label={t('book.backup.ownPassword')}
      value={value}
      onChange={(e) => onChange(e.currentTarget.value)}
      // Not "current-password": the browser must not offer to save it (#250).
      autoComplete="new-password"
      disabled={disabled}
      maw={320}
    />
  )
}

/** What the user is told of the book that is replaced, and confirms, by the state it is in. */
const REPLACES = {
  open: {
    title: 'book.backup.replacesTitle',
    text: 'book.backup.replaces',
    understood: 'book.backup.replaceUnderstood',
  },
  locked: {
    title: 'book.backup.setAsideTitle',
    text: 'book.backup.setAside',
    understood: 'book.backup.setAsideUnderstood',
  },
  damaged: {
    title: 'book.backup.damagedTitle',
    text: 'book.backup.damaged',
    understood: 'book.backup.damagedUnderstood',
  },
} as const

/**
 * Restore from a backup or an export: the file, its password, and the password or recovery key of the book in it.
 *
 * @param over what the backup's book takes the place of: a book, open or not, is kept, and the user
 *     must confirm it
 */
export function RestoreBackup({ over, onBack }: { over: RestoreOver; onBack: () => void }) {
  const { t } = useTranslation()
  const restore = useRestore()
  const machineKeyBusy = useMachineKeyBusy()
  const [file, setFile] = useState<File | null>(null)
  const [backupPassword, setBackupPassword] = useState('')
  const [withKey, setWithKey] = useState(false)
  const [bookSecret, setBookSecret] = useState('')
  const [understood, setUnderstood] = useState(false)
  // Not for a locked or damaged book: the password may be what was lost.
  const asked = useBookPasswordAsked() && over === 'open'
  const [ownPassword, setOwnPassword] = useState('')

  const ready =
    file &&
    backupPassword &&
    (understood || over === 'nothing') &&
    (ownPassword || !asked) &&
    !machineKeyBusy
  const code = codeOf(restore.error)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!ready || restore.isPending) return
    const typed = withKey ? bookSecret.trim() : bookSecret
    restore.mutate(
      {
        file,
        backupPassword: new Secret(backupPassword),
        secret: !typed
          ? undefined
          : withKey
            ? { recoveryKey: new Secret(typed) }
            : { password: new Secret(typed) },
        currentPassword: asked ? new Secret(ownPassword) : undefined,
        over,
      },
      {
        // The form can outlive the restore, if this window missed the screen shown meanwhile.
        onSuccess: onBack,
        // Only what was wrong is typed again; a recovery key with a typing error is fixed.
        onError: (e) => {
          if (codeOf(e) === 'BACKUP_PASSWORD_WRONG') setBackupPassword('')
          if (codeOf(e) === 'UNLOCK_FAILED' && !withKey) setBookSecret('')
          if (codeOf(e) === 'BOOK_PASSWORD_WRONG') setOwnPassword('')
        },
      },
    )
  }

  const message = () => {
    if (code === 'UNLOCK_FAILED') return t('book.backup.bookSecretWrong')
    return errorText(t, restore.error)
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        <Text size="sm">{t('book.backup.restoreIntro')}</Text>
        {restore.error &&
          !(over === 'open' && code === 'RESTORE_FAILED') &&
          code !== 'RESTORE_KEY_FILE_PENDING' && (
            <Alert color="red" role="alert">
              {message()}
            </Alert>
          )}
        <FileInput
          label={t('book.backup.file')}
          value={file}
          onChange={setFile}
          disabled={restore.isPending}
          maw={320}
        />
        <PasswordInput
          label={t('book.backup.password')}
          value={backupPassword}
          onChange={(e) => setBackupPassword(e.currentTarget.value)}
          // The browser must not offer to save it (#250).
          autoComplete="new-password"
          disabled={restore.isPending}
          maw={320}
        />
        {withKey ? (
          <TextInput
            label={t('book.backup.recoveryKey')}
            value={bookSecret}
            onChange={(e) => setBookSecret(e.currentTarget.value)}
            autoComplete="off"
            spellCheck={false}
            disabled={restore.isPending}
          />
        ) : (
          <PasswordInput
            label={t('book.backup.bookPassword')}
            description={t('book.backup.bookPasswordHint')}
            value={bookSecret}
            onChange={(e) => setBookSecret(e.currentTarget.value)}
            autoComplete="new-password"
            disabled={restore.isPending}
            maw={320}
          />
        )}
        <Button
          variant="subtle"
          size="compact-sm"
          w="fit-content"
          disabled={restore.isPending}
          onClick={() => {
            setWithKey((k) => !k)
            setBookSecret('')
          }}
        >
          {withKey ? t('book.backup.usePassword') : t('book.backup.useRecoveryKey')}
        </Button>
        {over !== 'nothing' && (
          <>
            <Alert color="yellow" title={t(REPLACES[over].title)}>
              {t(REPLACES[over].text)}
            </Alert>
            {asked && (
              <OwnPassword
                value={ownPassword}
                onChange={setOwnPassword}
                disabled={restore.isPending}
              />
            )}
            <Checkbox
              label={t(REPLACES[over].understood)}
              checked={understood}
              onChange={(e) => setUnderstood(e.currentTarget.checked)}
              disabled={restore.isPending}
            />
          </>
        )}
        <Group>
          <Button
            type="submit"
            color={over === 'nothing' ? undefined : 'red'}
            loading={restore.isPending}
            disabled={!ready}
          >
            {t('book.backup.restore')}
          </Button>
          <Button variant="subtle" onClick={onBack} disabled={restore.isPending}>
            {t('book.backup.back')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
