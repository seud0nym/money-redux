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
import { RecoveryKeyView } from './RecoveryKeyView'
import {
  Secret,
  STRONG_PASSWORD_LENGTH,
  useBeginSetup,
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
 */
export function SetupPage() {
  const { t } = useTranslation()
  const [recoveryKey, setRecoveryKey] = useState<string | null>(null)
  return (
    <Stack gap="md" maw={560}>
      <Title order={1}>{recoveryKey ? t('book.setup.keyTitle') : t('book.setup.title')}</Title>
      {recoveryKey ? (
        <ConfirmKey recoveryKey={recoveryKey} onBack={() => setRecoveryKey(null)} />
      ) : (
        <ChoosePassword onKey={setRecoveryKey} />
      )}
    </Stack>
  )
}

function ChoosePassword({ onKey }: { onKey: (key: string) => void }) {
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

function ConfirmKey({ recoveryKey, onBack }: { recoveryKey: string; onBack: () => void }) {
  const { t } = useTranslation()
  const finish = useFinishSetup()
  const [lastGroup, setLastGroup] = useState('')

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!lastGroup.trim()) return
    finish.mutate(lastGroup.trim())
  }

  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="md">
        <Text>{t('book.setup.keyIntro')}</Text>
        <RecoveryKeyView recoveryKey={recoveryKey} />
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
