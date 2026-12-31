import { Alert, Button, Code, Group, PasswordInput, Stack, Text, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import {
  downloadMachineKey,
  Secret,
  useMachineKey,
  useMakeMachineKey,
  useBookChangeBusy,
  useKeyChangeStaged,
  useKeyGeneration,
  useRevokeMachineKey,
} from './useBook'

type Open = 'make' | 'revoke' | null

/**
 * Settings → Machine key (docs/schema-design.md D18.5), for an encrypted book in a window that may
 * send secrets: make a machine key, shown once, or revoke it, each after the password is typed
 * again. The key is held in this component's state only, and dropped by *Done* or by leaving the
 * page. Its download holds the key alone, on one line, so it can be the file that `book-key-file`
 * names, or be added to the one that holds other books' keys.
 */
export function MachineKeySettings() {
  const { t } = useTranslation()
  const present = useMachineKey()
  const make = useMakeMachineKey()
  const revoke = useRevokeMachineKey()
  const [open, setOpen] = useState<Open>(null)
  const [password, setPassword] = useState('')
  const [kept, setShown] = useState<{ key: string; generation: number } | null>(null)
  const generation = useKeyGeneration()
  // A re-key, removing encryption or a password change running in this window: making or revoking
  // waits for it, and it waits for these, so a key is never shown for a book it no longer opens.
  const keyChangeBusy = useBookChangeBusy()
  // A new recovery key shown and not yet confirmed: making or revoking would drop it on the server.
  const rotationStaged = useKeyChangeStaged()
  const otherChangeBusy = keyChangeBusy || rotationStaged
  // A key whose wrap has gone (a rotation, or a password changed with the recovery key) is
  // forgotten, so it cannot come back if another key is made later in another window.
  if (kept && present.data === false) setShown(null)
  // A key shown before the recovery key was replaced or encryption removed no longer opens the book.
  const shown = kept && kept.generation === generation && present.data !== false ? kept.key : null

  const close = () => {
    setOpen(null)
    setPassword('')
    make.reset()
    revoke.reset()
  }

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!password || otherChangeBusy) return
    if (open === 'make') {
      make.mutate(new Secret(password), {
        onSuccess: (key) => {
          setShown({ key, generation })
          setOpen(null)
          // The key now lives only in this component's state, not in the mutation cache.
          make.reset()
        },
        onSettled: () => setPassword(''),
      })
    } else if (open === 'revoke') {
      revoke.mutate(new Secret(password), {
        onSuccess: () => setOpen(null),
        onSettled: () => setPassword(''),
      })
    }
  }

  const pending = make.isPending || revoke.isPending
  const error = make.error ?? revoke.error

  return (
    <Stack gap="sm">
      <Title order={3}>{t('book.machineKey.title')}</Title>
      <Text size="sm">{t('book.machineKey.intro')}</Text>
      <Text size="sm">{t('book.machineKey.place')}</Text>
      <Text size="sm">{t('book.machineKey.severalBooks')}</Text>
      <Text size="sm">{t('book.machineKey.protects')}</Text>
      {present.isError ? (
        <Alert color="red" role="alert">
          {t('book.machineKey.stateFailed')}
        </Alert>
      ) : present.data !== undefined ? (
        <Text size="sm" data-testid="machine-key-state">
          {present.data ? t('book.machineKey.present') : t('book.machineKey.absent')}
        </Text>
      ) : null}
      {shown ? (
        <Stack gap="xs">
          <Text fw={600}>{t('book.machineKey.label')}</Text>
          <Code block data-testid="machine-key" fz="lg">
            {shown}
          </Code>
          <Text size="sm">{t('book.machineKey.shownOnce')}</Text>
          <Group>
            <Button variant="default" onClick={() => downloadMachineKey(shown + '\n')}>
              {t('book.machineKey.download')}
            </Button>
            <Button variant="subtle" onClick={() => setShown(null)}>
              {t('book.machineKey.done')}
            </Button>
          </Group>
        </Stack>
      ) : open ? (
        <form onSubmit={submit} noValidate autoComplete="off">
          <Stack gap="sm">
            <Text size="sm">
              {open === 'make'
                ? present.data
                  ? t('book.machineKey.replaceIntro')
                  : t('book.machineKey.makeIntro')
                : t('book.machineKey.revokeIntro')}
            </Text>
            {error ? (
              <Alert color="red" role="alert">
                {errorText(t, error)}
              </Alert>
            ) : null}
            {rotationStaged ? (
              <Alert color="yellow" data-testid="machine-key-wait">
                {t('book.machineKey.waitForRotate')}
              </Alert>
            ) : null}
            <PasswordInput
              label={t('book.machineKey.password')}
              value={password}
              onChange={(e) => setPassword(e.currentTarget.value)}
              // The browser must not offer to save it (#250).
              autoComplete="new-password"
              maw={320}
            />
            <Group>
              <Button
                type="submit"
                color={open === 'revoke' ? 'red' : undefined}
                loading={pending}
                disabled={!password || otherChangeBusy}
              >
                {open === 'make'
                  ? present.data
                    ? t('book.machineKey.replace')
                    : t('book.machineKey.make')
                  : t('book.machineKey.revoke')}
              </Button>
              <Button variant="subtle" onClick={close} disabled={pending}>
                {t('book.setup.cancel')}
              </Button>
            </Group>
          </Stack>
        </form>
      ) : present.data === undefined ? null : (
        // Offered only once it is known whether a key exists, so replacing one is never a surprise.
        <Group>
          <Button variant="default" onClick={() => setOpen('make')}>
            {present.data ? t('book.machineKey.replace') : t('book.machineKey.make')}
          </Button>
          {present.data ? (
            <Button variant="default" color="red" onClick={() => setOpen('revoke')}>
              {t('book.machineKey.revoke')}
            </Button>
          ) : null}
        </Group>
      )}
    </Stack>
  )
}
