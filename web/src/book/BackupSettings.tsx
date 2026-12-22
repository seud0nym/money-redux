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
import { useBackUp, useRestore } from './useBackup'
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
 * Settings → Backup (docs/schema-design.md D13, D18.7): a full backup with its own password, and
 * restoring one over the open book. Passwords and keys are held in component state only.
 */
export function BackupSettings() {
  const { t } = useTranslation()
  const data = useKnownBookState()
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
          <MakeBackup encrypted={data.encrypted === true} />
          <Stack gap="sm">
            <Title order={3}>{t('book.backup.restoreTitle')}</Title>
            {restoring ? (
              <RestoreBackup replaces onBack={() => setRestoring(false)} />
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

/** Back up this book: the backup password twice, then the file. */
function MakeBackup({ encrypted }: { encrypted: boolean }) {
  const { t } = useTranslation()
  const backUp = useBackUp()
  const busy = useBookChangeBusy()
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [tried, setTried] = useState(false)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setTried(true)
    if (!password || password !== again || busy) return
    backUp.mutate(new Secret(password), {
      onSuccess: () => {
        setPassword('')
        setAgain('')
        setTried(false)
      },
    })
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        <Title order={3}>{t('book.backup.makeTitle')}</Title>
        <Text size="sm">{t('book.backup.makeIntro')}</Text>
        <Text size="sm">{encrypted ? t('book.backup.inside') : t('book.backup.insidePlain')}</Text>
        <Text size="sm">
          {encrypted ? t('book.backup.strength') : t('book.backup.strengthPlain')}
        </Text>
        {backUp.error && (
          <Alert color="red" role="alert">
            {KEY_FILE.has(codeOf(backUp.error) ?? '')
              ? t('book.backup.keyFile')
              : errorText(t, backUp.error)}
          </Alert>
        )}
        {backUp.isSuccess && (
          <Alert color="green" role="status">
            {t('book.backup.made')}
          </Alert>
        )}
        <NewPassword
          password={password}
          again={again}
          onPassword={setPassword}
          onAgain={setAgain}
          tried={tried}
          labels={{ password: t('book.backup.password'), again: t('book.backup.passwordAgain') }}
          disabled={backUp.isPending}
        />
        <Text size="sm">{t('book.backup.lost')}</Text>
        <Group>
          <Button type="submit" loading={backUp.isPending} disabled={!password || busy}>
            {t('book.backup.make')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}

/**
 * Restore from a backup: the file, its password, and the password or recovery key of the book in it.
 *
 * @param replaces whether there is an open book, which the user must confirm is replaced
 */
export function RestoreBackup({ replaces, onBack }: { replaces: boolean; onBack: () => void }) {
  const { t } = useTranslation()
  const restore = useRestore()
  const machineKeyBusy = useMachineKeyBusy()
  const [file, setFile] = useState<File | null>(null)
  const [backupPassword, setBackupPassword] = useState('')
  const [withKey, setWithKey] = useState(false)
  const [bookSecret, setBookSecret] = useState('')
  const [understood, setUnderstood] = useState(false)

  const ready = file && backupPassword && (understood || !replaces) && !machineKeyBusy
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
        replace: replaces,
      },
      {
        // The form can outlive the restore, if this window missed the screen shown meanwhile.
        onSuccess: onBack,
        // Only what was wrong is typed again; a recovery key with a typing error is fixed.
        onError: (e) => {
          if (codeOf(e) === 'BACKUP_PASSWORD_WRONG') setBackupPassword('')
          if (codeOf(e) === 'UNLOCK_FAILED' && !withKey) setBookSecret('')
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
          !(replaces && code === 'RESTORE_FAILED') &&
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
        {replaces && (
          <>
            <Alert color="yellow" title={t('book.backup.replacesTitle')}>
              {t('book.backup.replaces')}
            </Alert>
            <Checkbox
              label={t('book.backup.replaceUnderstood')}
              checked={understood}
              onChange={(e) => setUnderstood(e.currentTarget.checked)}
              disabled={restore.isPending}
            />
          </>
        )}
        <Group>
          <Button
            type="submit"
            color={replaces ? 'red' : undefined}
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
