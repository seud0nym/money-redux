import {
  Alert,
  Button,
  Group,
  Modal,
  NativeSelect,
  Stack,
  Switch,
  Textarea,
  TextInput,
} from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { useCurrencyCodes } from '../api/useCurrencies'
import { SECURITY_KINDS, useSaveSecurity, type Security } from './useSecurities'

/** An empty text box means no value. */
const orNull = (s: string) => (s.trim() === '' ? null : s.trim())

/**
 * The dialog that makes or edits a security.
 *
 * @param start what a new one starts with
 * @param onSaved given the security as saved, before the dialog closes
 */
export function SecurityForm({
  security,
  start,
  onSaved,
  onClose,
}: {
  security: Security | null
  start?: { name: string; currencyCode: string }
  onSaved?: (saved: Security) => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  const currencies = useCurrencyCodes()
  const save = useSaveSecurity()
  const [name, setName] = useState(security?.name ?? start?.name ?? '')
  const [symbol, setSymbol] = useState(security?.symbol ?? '')
  const [exchange, setExchange] = useState(security?.exchange ?? '')
  const [kind, setKind] = useState(security?.kind ?? 'share')
  const [currencyCode, setCurrencyCode] = useState(
    security?.currencyCode ?? start?.currencyCode ?? '',
  )
  const [hidden, setHidden] = useState(security?.hidden ?? false)
  const [closed, setClosed] = useState(security?.closed ?? false)
  const [taxExempt, setTaxExempt] = useState(security?.taxExempt ?? false)
  const [maturityOn, setMaturityOn] = useState(security?.maturityOn ?? '')
  const [notes, setNotes] = useState(security?.notes ?? '')
  const [missing, setMissing] = useState(false)

  // The current currency stays choosable even if it has since been disabled.
  const codes = [
    ...new Set([...(currencies.data ?? []), ...(security ? [security.currencyCode] : [])]),
  ]
  const chosen = currencyCode || codes[0] || ''
  const against = (field: string) =>
    save.error instanceof ApiError && save.error.params.field === field
      ? errorText(t, save.error)
      : undefined

  const submit = (e: SyntheticEvent) => {
    e.preventDefault()
    if (name.trim() === '' || chosen === '') {
      setMissing(true)
      return
    }
    setMissing(false)
    save.mutate(
      {
        uid: security?.uid,
        version: security?.version,
        body: {
          name: name.trim(),
          symbol: orNull(symbol),
          exchange: orNull(exchange),
          kind,
          currencyCode: chosen,
          hidden,
          closed,
          taxExempt,
          maturityOn: orNull(maturityOn),
          notes: orNull(notes),
        },
      },
      {
        onSuccess: (saved) => {
          onSaved?.(saved)
          onClose()
        },
      },
    )
  }

  return (
    <Modal
      opened
      onClose={onClose}
      title={security ? t('securities.editTitle') : t('securities.newTitle')}
    >
      <Stack component="form" onSubmit={submit}>
        <TextInput
          label={t('securities.name')}
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          error={missing && name.trim() === '' ? t('securities.nameRequired') : against('name')}
          data-autofocus
        />
        <Group grow align="flex-start">
          <TextInput
            label={t('securities.symbol')}
            value={symbol}
            onChange={(e) => setSymbol(e.currentTarget.value)}
            error={against('symbol')}
          />
          <TextInput
            label={t('securities.exchange')}
            value={exchange}
            onChange={(e) => setExchange(e.currentTarget.value)}
            error={against('exchange')}
          />
        </Group>
        <NativeSelect
          label={t('securities.kind')}
          value={kind}
          onChange={(e) => setKind(e.currentTarget.value)}
          data={SECURITY_KINDS.map((k) => ({ value: k, label: t(`securities.kinds.${k}`) }))}
        />
        <NativeSelect
          label={t('securities.currency')}
          value={chosen}
          onChange={(e) => setCurrencyCode(e.currentTarget.value)}
          data={codes}
          disabled={security?.currencyLocked}
          description={security?.currencyLocked ? t('securities.currencyLocked') : undefined}
          error={against('currencyCode')}
        />
        <TextInput
          type="date"
          label={t('securities.maturityOn')}
          value={maturityOn}
          onChange={(e) => setMaturityOn(e.currentTarget.value)}
          error={against('maturityOn')}
        />
        <Switch
          label={t('securities.taxExempt')}
          checked={taxExempt}
          onChange={(e) => setTaxExempt(e.currentTarget.checked)}
        />
        <Switch
          label={t('securities.hidden')}
          checked={hidden}
          onChange={(e) => setHidden(e.currentTarget.checked)}
        />
        <Switch
          label={t('securities.closed')}
          checked={closed}
          onChange={(e) => setClosed(e.currentTarget.checked)}
        />
        <Textarea
          label={t('securities.notes')}
          value={notes}
          onChange={(e) => setNotes(e.currentTarget.value)}
          error={against('notes')}
          autosize
          minRows={2}
        />
        {save.isError && (
          <Alert color="red" role="alert">
            {errorText(t, save.error)}
          </Alert>
        )}
        <Button type="submit" loading={save.isPending}>
          {t('securities.save')}
        </Button>
      </Stack>
    </Modal>
  )
}
