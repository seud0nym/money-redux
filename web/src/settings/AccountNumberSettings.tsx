import { Alert, Button, Checkbox, Group, Stack, Text, Title } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { useKnownBookState } from '../book/useBook'
import { useFormatLocale } from './FormatSettings'
import { useAccountNumbers, useKeepAccountNumbers } from './useAccountNumbers'

/**
 * Settings → Account numbers (docs/schema-design.md, D11): whether the book keeps whole account
 * numbers. Turning it off removes those it has, so it asks first when there are any.
 */
export function AccountNumberSettings() {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const book = useKnownBookState()
  const { data, error } = useAccountNumbers()
  const save = useKeepAccountNumbers()
  const [asking, setAsking] = useState(false)
  const on = data?.keepFull === true
  const accounts = data?.accounts ?? 0
  const count = { count: accounts, number: new Intl.NumberFormat(locale).format(accounts) }
  const failed = save.error ?? error

  return (
    <Stack gap="sm" maw={560} component="section" aria-label={t('settings.accountNumbers.title')}>
      <Title order={2}>{t('settings.accountNumbers.title')}</Title>
      <Text size="sm">{t('settings.accountNumbers.intro')}</Text>
      {failed && <Alert color="red">{errorText(t, failed)}</Alert>}
      {data && (
        <Checkbox
          label={t('settings.accountNumbers.keep')}
          checked={on}
          disabled={save.isPending || asking}
          onChange={(e) => {
            if (!e.currentTarget.checked && accounts > 0) setAsking(true)
            else save.mutate(e.currentTarget.checked)
          }}
        />
      )}
      {asking && (
        <Alert color="yellow">
          <Stack gap="sm">
            <Text size="sm">{t('settings.accountNumbers.remove', count)}</Text>
            <Group>
              <Button
                color="red"
                loading={save.isPending}
                onClick={() => save.mutate(false, { onSettled: () => setAsking(false) })}
              >
                {t('settings.accountNumbers.removeConfirm')}
              </Button>
              <Button variant="subtle" disabled={save.isPending} onClick={() => setAsking(false)}>
                {t('settings.accountNumbers.removeCancel')}
              </Button>
            </Group>
          </Stack>
        </Alert>
      )}
      {on && !asking && (
        <Text size="sm">
          {accounts > 0
            ? t('settings.accountNumbers.kept', count)
            : t('settings.accountNumbers.importNext')}
        </Text>
      )}
      {on && book?.encrypted === false && (
        <Alert color="yellow">{t('settings.accountNumbers.notEncrypted')}</Alert>
      )}
    </Stack>
  )
}
