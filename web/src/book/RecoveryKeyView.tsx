import { Button, Code, Stack, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { downloadRecoveryKey } from './useBook'

/** A long key wraps, so that all of it, the last group included, is in view to be written down. */
const WRAP = { whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' } as const

/**
 * The recovery key as the user keeps it, with a text download made in the browser from this state.
 * With `hex`, also the form other programs (SQLCipher, DB Browser for SQLite) take.
 */
export function RecoveryKeyView({ recoveryKey, hex }: { recoveryKey: string; hex?: string }) {
  const { t } = useTranslation()
  const download = () => {
    const lines = [t('book.recovery.fileIntro'), '', recoveryKey]
    if (hex) lines.push('', t('book.recovery.hexLabel'), hex)
    downloadRecoveryKey(lines.join('\n') + '\n')
  }
  return (
    <Stack gap="xs">
      <Text fw={600}>{t('book.recovery.label')}</Text>
      <Code block data-testid="recovery-key" fz="lg" style={WRAP}>
        {recoveryKey}
      </Code>
      {hex && (
        <>
          <Text fw={600}>{t('book.recovery.hexLabel')}</Text>
          <Text size="sm">{t('book.recovery.hexHint')}</Text>
          <Code block data-testid="recovery-key-hex" style={WRAP}>
            {hex}
          </Code>
        </>
      )}
      <Button variant="default" onClick={download} w="fit-content">
        {t('book.recovery.download')}
      </Button>
    </Stack>
  )
}
