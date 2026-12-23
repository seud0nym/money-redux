import { Affix, Button, CloseButton, Group, Paper, Stack, Text } from '@mantine/core'
import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { useLock, useSecretsBlocked } from './useBook'

/** Long enough to read the message and reach for the button. */
export const STILL_UNLOCKED_MS = 15_000

/**
 * Says why a window opened on the book without asking for its password (D18.4), with Lock now. It
 * closes itself after {@link STILL_UNLOCKED_MS}, but not while the pointer or the focus is on it,
 * nor while Lock now is running or has failed. It takes no focus; screen readers hear it through
 * the status region, which is on the page before the message is put in it.
 */
export function StillUnlockedNotice({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation()
  const lock = useLock()
  const blocked = useSecretsBlocked()
  const [filled, setFilled] = useState(false)
  const [hovered, setHovered] = useState(false)
  const [focused, setFocused] = useState(false)
  const held = hovered || focused || lock.isPending || lock.isError

  useEffect(() => {
    const timer = setTimeout(() => setFilled(true))
    return () => clearTimeout(timer)
  }, [])
  useEffect(() => {
    if (held) return
    const timer = setTimeout(onClose, STILL_UNLOCKED_MS)
    return () => clearTimeout(timer)
  }, [held, onClose])

  return (
    <Affix position={{ bottom: 16, right: 16 }}>
      <div
        role="status"
        onPointerEnter={() => setHovered(true)}
        onPointerLeave={() => setHovered(false)}
        onFocus={() => setFocused(true)}
        onBlur={(e) => {
          if (!e.currentTarget.contains(e.relatedTarget)) setFocused(false)
        }}
      >
        {filled && (
          <Paper withBorder shadow="md" p="md" maw={360}>
            <Stack gap="sm">
              <Group wrap="nowrap" align="flex-start" justify="space-between">
                <Text size="sm">{t('book.stillUnlocked.message')}</Text>
                <CloseButton aria-label={t('book.stillUnlocked.dismiss')} onClick={onClose} />
              </Group>
              {lock.error && (
                <Text size="sm" c="red">
                  {errorText(t, lock.error)}
                </Text>
              )}
              {!blocked && (
                <Group justify="flex-end">
                  <Button size="compact-sm" loading={lock.isPending} onClick={() => lock.mutate()}>
                    {t('book.lock')}
                  </Button>
                </Group>
              )}
            </Stack>
          </Paper>
        )}
      </div>
    </Affix>
  )
}
