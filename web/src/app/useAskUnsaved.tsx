import { Button, Group, Modal, Stack, Text } from '@mantine/core'
import { type ReactNode, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { hasUnsaved } from './unsaved'

/**
 * For what takes the page away: does it at once, or, if the page holds something typed and not saved,
 * only once the user has agreed to lose that.
 *
 * @param onKeep called when they have not
 * @returns the function to call with what to do, and the question to put on the page
 */
export function useAskUnsaved(onKeep?: () => void): [(go: () => void) => void, ReactNode] {
  const { t } = useTranslation()
  const [asked, setAsked] = useState<{ go: () => void }>()

  const ask = (go: () => void) => {
    if (hasUnsaved()) setAsked({ go })
    else go()
  }
  const keep = () => {
    setAsked(undefined)
    onKeep?.()
  }
  const discard = () => {
    setAsked(undefined)
    asked?.go()
  }

  return [
    ask,
    // The second click of a double click is not an answer.
    <Modal
      key="unsaved"
      opened={asked !== undefined}
      onClose={keep}
      closeOnClickOutside={false}
      title={t('unsaved.title')}
      closeButtonProps={{ 'aria-label': t('unsaved.keep') }}
    >
      <Stack>
        <Text size="sm">{t('unsaved.body')}</Text>
        <Group justify="end">
          <Button variant="default" onClick={discard}>
            {t('unsaved.discard')}
          </Button>
          <Button onClick={keep} data-autofocus>
            {t('unsaved.keep')}
          </Button>
        </Group>
      </Stack>
    </Modal>,
  ]
}
