import { Alert, Button, Group, Text } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { useNavigate } from 'react-router-dom'
import { bookKey } from '../api/whichBook'
import { useKnownBookState } from './useBook'

/** Session storage, for each book: hidden until the app is next opened, never for good (D18.9). */
export const PLAIN_NOTICE_DISMISSED = 'moneyredux.plainBookNoticeDismissed'

function dismissedThisSession() {
  try {
    return sessionStorage.getItem(bookKey(PLAIN_NOTICE_DISMISSED)) === '1'
  } catch {
    return false
  }
}

/**
 * The lasting notice on a plain book: *This book is not encrypted…*, with *Encrypt*. It can be
 * hidden only for the session.
 */
export function PlainBookNotice() {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const data = useKnownBookState()
  const [dismissed, setDismissed] = useState(dismissedThisSession)

  if (!data || data.state !== 'UNLOCKED' || data.encrypted || dismissed) return null

  const dismiss = () => {
    try {
      sessionStorage.setItem(bookKey(PLAIN_NOTICE_DISMISSED), '1')
    } catch {
      // Storage refused: hidden for this page only.
    }
    setDismissed(true)
  }

  return (
    <Alert
      color="yellow"
      role="status"
      mb="md"
      withCloseButton
      closeButtonLabel={t('book.notice.dismiss')}
      onClose={dismiss}
    >
      <Group justify="space-between" align="flex-start" wrap="wrap">
        <Text size="sm" style={{ flex: '1 1 12rem' }}>
          {t('book.notice.plain')}
        </Text>
        <Button
          size="compact-sm"
          variant="light"
          style={{ flexShrink: 0 }}
          onClick={() => void navigate('/settings#security')}
        >
          {t('book.notice.encrypt')}
        </Button>
      </Group>
    </Alert>
  )
}
