import { Alert, Button, Group, Stack, TextInput } from '@mantine/core'
import { useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { useUnsaved } from '../app/unsaved'
import { parseAmount } from '../lib/amount'
import type { MinorUnits } from '../lib/currency'
import { today } from '../lib/date'
import { newUid } from '../lib/uid'
import { useCreateValuation } from './useInvestments'

/** Records what an account kept by valuation is worth on a day. */
export function ValuationForm({
  account,
  units,
  locale,
}: {
  account: { uid: string; currency: string }
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  const create = useCreateValuation()
  const [postedOn, setPostedOn] = useState(today())
  const [value, setValue] = useState('')
  useUnsaved(value !== '')
  // A value typed keeps the currency it was typed in, so that the server can refuse it once the
  // account is in another.
  const [currency, setCurrency] = useState(account.currency)
  if (currency !== account.currency && !value.trim()) setCurrency(account.currency)
  const [invalid, setInvalid] = useState(false)
  // One uid per attempt: kept while the same request is sent again (after an error), new once it has
  // been recorded or when the request changes, so a retry cannot make a second valuation.
  const attempt = useRef<{ uid: string; postedOn: string; valueCents: number } | null>(null)

  const submit = () => {
    const valueCents = parseAmount(value, units(currency), locale)
    if (valueCents === null || !postedOn) {
      setInvalid(true)
      return
    }
    setInvalid(false)
    const prev = attempt.current
    const uid =
      prev && prev.postedOn === postedOn && prev.valueCents === valueCents ? prev.uid : newUid()
    attempt.current = { uid, postedOn, valueCents }
    create.mutate(
      { accountUid: account.uid, uid, postedOn, valueCents, currencyCode: currency },
      {
        onSuccess: () => {
          attempt.current = null
          setValue('')
        },
      },
    )
  }

  return (
    <Stack gap="xs">
      <Group
        align="flex-end"
        component="form"
        onSubmit={(e) => {
          e.preventDefault()
          submit()
        }}
      >
        <TextInput
          type="date"
          label={t('investments.valuationDate')}
          value={postedOn}
          onChange={(e) => setPostedOn(e.currentTarget.value)}
        />
        <TextInput
          label={t('investments.valuationIn', { currency })}
          value={value}
          onChange={(e) => setValue(e.currentTarget.value)}
          error={invalid ? t('investments.valueInvalid') : undefined}
        />
        <Button type="submit" loading={create.isPending}>
          {t('investments.recordValuation')}
        </Button>
      </Group>
      {create.isError && (
        <Alert color="red" role="alert">
          {errorText(t, create.error)}
        </Alert>
      )}
    </Stack>
  )
}
