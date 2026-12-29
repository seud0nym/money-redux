import { Button, Code, Group, Text } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api } from '../api/client'
import { apiError, errorText } from '../api/errors'

/**
 * The account's whole number, hidden until the user asks for it. It is read then, and held in this
 * component's state only, so it goes with *Hide* or by leaving the page.
 */
export function FullAccountNumber({ uid }: { uid: string }) {
  const { t } = useTranslation()
  const [number, setNumber] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>()

  const show = async () => {
    setBusy(true)
    setError(undefined)
    try {
      const { data, error } = await api.GET('/api/accounts/{uid}/number', {
        params: { path: { uid } },
      })
      if (error || !data?.accountNumber) throw apiError(error)
      setNumber(data.accountNumber)
    } catch (e) {
      setError(e)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div>
      <Group gap="xs">
        <Text size="sm">{t('accounts.form.fullNumber')}</Text>
        {number !== null && <Code data-testid="full-number">{number}</Code>}
        <Button
          size="compact-sm"
          variant="default"
          loading={busy}
          onClick={() => (number === null ? void show() : setNumber(null))}
        >
          {t(number === null ? 'accounts.form.showNumber' : 'accounts.form.hideNumber')}
        </Button>
      </Group>
      {error !== undefined && (
        <Text size="sm" c="red" role="alert">
          {errorText(t, error)}
        </Text>
      )}
    </div>
  )
}
