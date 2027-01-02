import {
  Alert,
  Button,
  Checkbox,
  Group,
  PasswordInput,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useState, type ReactNode, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { RecoveryKeyView } from './RecoveryKeyView'
import {
  Secret,
  setRekeyDone,
  STRONG_PASSWORD_LENGTH,
  useBeginEncrypt,
  useBeginRotate,
  useChangePassword,
  useFinishEncrypt,
  useFinishRotate,
  useKnownBookState,
  useRekeyDone,
  useMachineKeyBusy,
  useStageKeyChange,
  useRemoveEncryption,
  type IssuedKey,
  type RekeyDone,
} from './useBook'

/*
 * Settings → Security's changes to the book's encryption (docs/schema-design.md D18.6): encrypt a
 * plain book, change the password, replace the recovery key, remove encryption. The book is copied,
 * checked and swapped in by the server; meanwhile every window shows the re-keying screen. Passwords
 * and recovery keys are held in component state only, and a mutation's secret goes in a Secret box.
 */

/** Two password fields, with the short-password warning that never refuses (D18.8). */
export function NewPassword({
  password,
  again,
  onPassword,
  onAgain,
  tried,
  labels,
  disabled,
}: {
  password: string
  again: string
  onPassword: (v: string) => void
  onAgain: (v: string) => void
  tried: boolean
  labels: { password: string; again: string }
  disabled?: boolean
}) {
  const { t } = useTranslation()
  const weak = password.length > 0 && [...password].length < STRONG_PASSWORD_LENGTH
  const mismatch = (again.length > 0 || tried) && password !== again
  return (
    <>
      <PasswordInput
        label={labels.password}
        value={password}
        onChange={(e) => onPassword(e.currentTarget.value)}
        // The browser must not offer to save it (#250).
        autoComplete="new-password"
        description={weak ? t('book.setup.weak') : undefined}
        disabled={disabled}
        maw={320}
      />
      <PasswordInput
        label={labels.again}
        value={again}
        onChange={(e) => onAgain(e.currentTarget.value)}
        autoComplete="new-password"
        error={mismatch ? t('book.setup.mismatch') : undefined}
        disabled={disabled}
        maw={320}
      />
    </>
  )
}

/** The current password, never offered for saving. */
function CurrentPassword({ value, onChange }: { value: string; onChange: (v: string) => void }) {
  const { t } = useTranslation()
  return (
    <PasswordInput
      label={t('book.security.currentPassword')}
      value={value}
      onChange={(e) => onChange(e.currentTarget.value)}
      autoComplete="new-password"
      maw={320}
    />
  )
}

/** The new recovery key, and its last group typed back to confirm it has been saved. */
function ConfirmNewKey({
  recoveryKey,
  submitLabel,
  pending,
  error,
  onConfirm,
  onBack,
  children,
}: {
  recoveryKey: string
  submitLabel: string
  pending: boolean
  error: unknown
  onConfirm: (lastGroup: string) => void
  onBack: () => void
  children?: ReactNode
}) {
  const { t } = useTranslation()
  const [lastGroup, setLastGroup] = useState('')
  const machineKeyBusy = useMachineKeyBusy()
  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!lastGroup.trim() || machineKeyBusy) return
    onConfirm(lastGroup.trim())
  }
  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        <Text>{t('book.setup.keyIntro')}</Text>
        <RecoveryKeyView recoveryKey={recoveryKey} />
        <Text size="sm">{t('book.lost')}</Text>
        {children}
        {error ? (
          <Alert color="red" role="alert">
            {errorText(t, error)}
          </Alert>
        ) : null}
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
          <Button type="submit" loading={pending} disabled={!lastGroup.trim() || machineKeyBusy}>
            {submitLabel}
          </Button>
          <Button variant="subtle" onClick={onBack} disabled={pending}>
            {t('book.setup.cancel')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}

/** What is left on the disk after the plain book is replaced; no wipe is claimed (D18.6 step 6). */
function ResidueWarning() {
  const { t } = useTranslation()
  return (
    <Alert color="yellow" title={t('book.security.residueTitle')}>
      <Stack gap="xs">
        <Text size="sm">{t('book.security.residue')}</Text>
        <Text size="sm">{t('book.security.residueBackups')}</Text>
      </Stack>
    </Alert>
  )
}

/** The persistent notice reports these, including when the form has unmounted. */
const REPORTED_BY_NOTICE = [
  'BOOK_REKEY_FAILED',
  'BOOK_REKEY_PLAIN_COPY_LEFT',
  'BOOK_REKEY_KEY_FILE_PENDING',
]

function rekeyFormError(error: unknown) {
  return error instanceof ApiError && REPORTED_BY_NOTICE.includes(error.code) ? null : error
}

/** The changes that are made, but whose key file a start is still to finish. */
const PENDING = {
  encryptedPending: 'encrypted',
  decryptedPending: 'decrypted',
  rotatedPending: 'rotated',
} as const

function isPending(done: RekeyDone): done is keyof typeof PENDING {
  return done in PENDING
}

/** The change that just finished, reported after the re-keying screen gave the app back. */
export function RekeyDoneNotice({ encryptionOnly = false }: { encryptionOnly?: boolean }) {
  const { t } = useTranslation()
  const done = useRekeyDone()
  // A restore is reported by the backup section.
  if (!done || done === 'restored' || done === 'restoreFailed' || done === 'restorePending') {
    return null
  }
  const pending = isPending(done)
  const change = isPending(done) ? PENDING[done] : done
  if (encryptionOnly && change !== 'encrypted' && change !== 'failed') return null
  return (
    <Alert
      color={change === 'failed' ? 'red' : pending || change === 'decrypted' ? 'yellow' : 'green'}
      role={change === 'failed' || pending ? 'alert' : 'status'}
      withCloseButton
      closeButtonLabel={t('book.security.hide')}
      onClose={() => setRekeyDone(null)}
    >
      <Stack gap="xs">
        <Text size="sm">
          {change === 'failed' ? t('errors.BOOK_REKEY_FAILED') : t(`book.security.done.${change}`)}
        </Text>
        {pending && <Text size="sm">{t('errors.BOOK_REKEY_KEY_FILE_PENDING')}</Text>}
        {change === 'encrypted' && (
          <>
            <Text size="sm">{t('book.security.residue')}</Text>
            <Text size="sm">{t('book.security.residueBackups')}</Text>
          </>
        )}
      </Stack>
    </Alert>
  )
}

/**
 * An unencrypted copy of the encrypted book is beside it: in Settings, and on the unlock screen,
 * since the book may not open. From the book's state, so it goes once the server has deleted it.
 */
export function PlainCopyLeftNotice() {
  const { t } = useTranslation()
  if (!useKnownBookState()?.plainCopyLeft) return null
  return (
    <Alert color="red" role="alert">
      {t('errors.BOOK_REKEY_PLAIN_COPY_LEFT')}
    </Alert>
  )
}

/**
 * Encrypt this book: a password, then the recovery key, then the copy (plain books only).
 *
 * @param onCancel given when an import's result offers it (D18.10): the user is asked to type the
 *     Money file's password again, and can still turn the offer down
 */
export function EncryptBook({ onCancel }: { onCancel?: () => void }) {
  const { t } = useTranslation()
  const begin = useBeginEncrypt()
  const finish = useFinishEncrypt()
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [tried, setTried] = useState(false)
  const [issued, setIssued] = useState<IssuedKey | null>(null)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setTried(true)
    if (!password || password !== again) return
    begin.mutate(new Secret(password), {
      onSuccess: (key) => {
        setPassword('')
        setAgain('')
        setTried(false)
        setIssued(key)
        // The key now lives only in this component's state, not in the mutation cache.
        begin.reset()
      },
    })
  }

  return (
    <Stack gap="sm">
      <Title order={3}>{t(onCancel ? 'import.encrypt.title' : 'book.security.encryptTitle')}</Title>
      {issued ? (
        <ConfirmNewKey
          recoveryKey={issued.recoveryKey}
          submitLabel={t('book.security.encryptFinish')}
          pending={finish.isPending}
          error={rekeyFormError(finish.error)}
          onConfirm={(lastGroup) => finish.mutate({ issuanceId: issued.issuanceId, lastGroup })}
          onBack={() => {
            setIssued(null)
            finish.reset()
          }}
        >
          <ResidueWarning />
        </ConfirmNewKey>
      ) : (
        <form onSubmit={submit} noValidate autoComplete="off">
          <Stack gap="sm">
            {onCancel && <Text size="sm">{t('import.encrypt.again')}</Text>}
            <Text size="sm">{t('book.security.encryptIntro')}</Text>
            <ResidueWarning />
            {begin.error ? (
              <Alert color="red" role="alert">
                {errorText(t, begin.error)}
              </Alert>
            ) : null}
            <NewPassword
              password={password}
              again={again}
              onPassword={setPassword}
              onAgain={setAgain}
              tried={tried}
              labels={{
                password: t(onCancel ? 'import.encrypt.password' : 'book.setup.password'),
                again: t('book.setup.confirm'),
              }}
            />
            <Group>
              <Button type="submit" loading={begin.isPending} disabled={!password}>
                {t('book.security.encryptContinue')}
              </Button>
              {onCancel && (
                <Button variant="subtle" onClick={onCancel} disabled={begin.isPending}>
                  {t('import.encrypt.decline')}
                </Button>
              )}
            </Group>
          </Stack>
        </form>
      )}
    </Stack>
  )
}

type Open = 'password' | 'rotate' | 'decrypt' | null

/**
 * For an encrypted book: change the password, replace the recovery key, remove encryption. One form
 * is open at a time.
 */
export function EncryptedBookActions() {
  const { t } = useTranslation()
  const [open, setOpen] = useState<Open>(null)
  const toggle = (which: Open) => setOpen((now) => (now === which ? null : which))
  const close = () => setOpen(null)
  return (
    <Stack gap="md">
      <Stack gap="sm">
        <Title order={3}>{t('book.security.changeTitle')}</Title>
        {open === 'password' ? (
          <ChangePassword onDone={close} />
        ) : (
          <Button variant="default" w="fit-content" onClick={() => toggle('password')}>
            {t('book.security.changeTitle')}
          </Button>
        )}
      </Stack>
      <Stack gap="sm">
        <Title order={3}>{t('book.security.rotateTitle')}</Title>
        <Text size="sm">{t('book.security.rotateIntro')}</Text>
        {open === 'rotate' ? (
          <ReplaceRecoveryKey onDone={close} />
        ) : (
          <Button variant="default" w="fit-content" onClick={() => toggle('rotate')}>
            {t('book.security.rotateTitle')}
          </Button>
        )}
      </Stack>
      <Stack gap="sm">
        <Title order={3}>{t('book.security.removeTitle')}</Title>
        <Text size="sm">{t('book.security.removeIntro')}</Text>
        {open === 'decrypt' ? (
          <RemoveEncryption onDone={close} />
        ) : (
          <Button variant="default" color="red" w="fit-content" onClick={() => toggle('decrypt')}>
            {t('book.security.removeTitle')}
          </Button>
        )}
      </Stack>
    </Stack>
  )
}

/** Before a change that the book's machine key does not survive: the server will start locked. */
function MachineKeyStops({ title, text }: { title: string; text: string }) {
  return (
    <Alert color="yellow" title={title} data-testid="machine-key-stops">
      <Text size="sm">{text}</Text>
    </Alert>
  )
}

/** Change password: the current one (or the recovery key), then the new one twice. */
function ChangePassword({ onDone }: { onDone: () => void }) {
  const { t } = useTranslation()
  const change = useChangePassword()
  const machineKeyBusy = useMachineKeyBusy()
  const signedIn = useKnownBookState()?.signedIn === true
  const [withKey, setWithKey] = useState(false)
  const [current, setCurrent] = useState('')
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [tried, setTried] = useState(false)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setTried(true)
    const credential = withKey ? current.trim() : current
    if (!credential || !password || password !== again || machineKeyBusy) return
    const secret = new Secret(credential)
    change.mutate(
      {
        ...(withKey ? { recoveryKey: secret } : { password: secret }),
        newPassword: new Secret(password),
      },
      {
        onSuccess: onDone,
        onSettled: () => {
          setCurrent('')
          setPassword('')
          setAgain('')
          setTried(false)
        },
      },
    )
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        <Text size="sm">{t('book.security.changeIntro')}</Text>
        {change.error ? (
          <Alert color="red" role="alert">
            {errorText(t, change.error)}
          </Alert>
        ) : null}
        {withKey ? (
          <TextInput
            label={t('book.unlock.recoveryKey')}
            value={current}
            onChange={(e) => setCurrent(e.currentTarget.value)}
            autoComplete="off"
            spellCheck={false}
          />
        ) : (
          <CurrentPassword value={current} onChange={setCurrent} />
        )}
        <Button
          variant="subtle"
          size="compact-sm"
          w="fit-content"
          onClick={() => {
            setWithKey((k) => !k)
            setCurrent('')
          }}
        >
          {withKey ? t('book.security.useCurrentPassword') : t('book.security.useRecoveryKey')}
        </Button>
        {/* Whether the book has one is not asked: another window may have made it since. */}
        {withKey ? (
          <MachineKeyStops
            title={t('book.machineKey.title')}
            text={t('book.security.changeMachineKey')}
          />
        ) : null}
        {withKey && signedIn ? (
          <Text size="sm">{t('book.security.changeSignInUnlock')}</Text>
        ) : null}
        <NewPassword
          password={password}
          again={again}
          onPassword={setPassword}
          onAgain={setAgain}
          tried={tried}
          labels={{
            password: t('book.security.newPassword'),
            again: t('book.security.newPasswordAgain'),
          }}
        />
        <Group>
          <Button
            type="submit"
            loading={change.isPending}
            disabled={!current || !password || machineKeyBusy}
          >
            {t('book.security.changeSubmit')}
          </Button>
          <Button variant="subtle" onClick={onDone} disabled={change.isPending}>
            {t('book.setup.cancel')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}

/** Replace the recovery key: the password typed again, then the new key confirmed. */
function ReplaceRecoveryKey({ onDone }: { onDone: () => void }) {
  const { t } = useTranslation()
  const begin = useBeginRotate()
  const finish = useFinishRotate()
  const [password, setPassword] = useState('')
  const [begun, setBegun] = useState<
    (IssuedKey & { machineKeyDropped: boolean; signInUnlockDropped: boolean }) | null
  >(null)
  // The key is replaced even when its key file is still to be finished.
  const replaced =
    finish.isSuccess ||
    (finish.error instanceof ApiError && finish.error.code === 'BOOK_REKEY_KEY_FILE_PENDING')
  // Until it is confirmed or this form is left, a machine key must not be made or revoked. The
  // form can stay mounted after the confirmation, if this window missed the re-keying screen.
  useStageKeyChange(begun !== null && !replaced)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!password) return
    begin.mutate(new Secret(password), {
      onSuccess: (answer) => {
        setBegun(answer)
        // The key now lives only in this component's state, not in the mutation cache.
        begin.reset()
      },
      onSettled: () => setPassword(''),
    })
  }

  if (begun) {
    return (
      <ConfirmNewKey
        recoveryKey={begun.recoveryKey}
        submitLabel={t('book.security.rotateFinish')}
        pending={finish.isPending}
        error={rekeyFormError(finish.error)}
        onConfirm={(lastGroup) =>
          finish.mutate({
            issuanceId: begun.issuanceId,
            lastGroup,
            machineKeyDropped: begun.machineKeyDropped,
          })
        }
        onBack={onDone}
      >
        <Text size="sm">{t('book.security.rotateOldKey')}</Text>
        {begun.machineKeyDropped ? (
          <MachineKeyStops
            title={t('book.security.machineKeyStopsTitle')}
            text={t('book.security.rotateMachineKey')}
          />
        ) : null}
        {begun.signInUnlockDropped ? (
          <Alert
            color="yellow"
            title={t('book.security.signInUnlockStopsTitle')}
            data-testid="sign-in-unlock-stops"
          >
            <Text size="sm">{t('book.security.rotateSignInUnlock')}</Text>
          </Alert>
        ) : null}
      </ConfirmNewKey>
    )
  }
  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        {begin.error ? (
          <Alert color="red" role="alert">
            {errorText(t, begin.error)}
          </Alert>
        ) : null}
        <CurrentPassword value={password} onChange={setPassword} />
        <Group>
          <Button type="submit" loading={begin.isPending} disabled={!password}>
            {t('book.security.rotateContinue')}
          </Button>
          <Button variant="subtle" onClick={onDone} disabled={begin.isPending}>
            {t('book.setup.cancel')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}

/** Remove encryption: the warning confirmed, and the password typed again. */
function RemoveEncryption({ onDone }: { onDone: () => void }) {
  const { t } = useTranslation()
  const remove = useRemoveEncryption()
  const machineKeyBusy = useMachineKeyBusy()
  const [password, setPassword] = useState('')
  const [understood, setUnderstood] = useState(false)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!password || !understood || machineKeyBusy) return
    remove.mutate(new Secret(password), { onSettled: () => setPassword('') })
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="sm">
        <Alert color="yellow" title={t('book.security.removeRiskTitle')}>
          <Stack gap="xs">
            <Text size="sm">{t('book.security.removeRisk')}</Text>
            <Text size="sm">{t('book.security.removeBeforeSwap')}</Text>
            <Text size="sm">{t('book.security.removeAfterSwap')}</Text>
          </Stack>
        </Alert>
        {rekeyFormError(remove.error) ? (
          <Alert color="red" role="alert">
            {errorText(t, remove.error)}
          </Alert>
        ) : null}
        <Checkbox
          label={t('book.security.removeUnderstood')}
          checked={understood}
          onChange={(e) => setUnderstood(e.currentTarget.checked)}
        />
        <CurrentPassword value={password} onChange={setPassword} />
        <Group>
          <Button
            type="submit"
            color="red"
            loading={remove.isPending}
            disabled={!password || !understood || machineKeyBusy}
          >
            {t('book.security.removeSubmit')}
          </Button>
          <Button variant="subtle" onClick={onDone} disabled={remove.isPending}>
            {t('book.setup.cancel')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
