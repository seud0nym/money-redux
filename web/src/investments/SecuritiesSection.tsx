import {
  Alert,
  Badge,
  Button,
  Group,
  Modal,
  NativeSelect,
  Stack,
  Switch,
  Table,
  Text,
  Textarea,
  TextInput,
  Title,
} from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { useCurrencyCodes } from '../api/useCurrencies'
import {
  SECURITY_KINDS,
  useDeleteSecurity,
  useSaveSecurity,
  useSecurities,
  type Security,
} from './useSecurities'

/** An empty text box means no value. */
const orNull = (s: string) => (s.trim() === '' ? null : s.trim())

function SecurityForm({ security, onClose }: { security: Security | null; onClose: () => void }) {
  const { t } = useTranslation()
  const currencies = useCurrencyCodes()
  const save = useSaveSecurity()
  const [name, setName] = useState(security?.name ?? '')
  const [symbol, setSymbol] = useState(security?.symbol ?? '')
  const [exchange, setExchange] = useState(security?.exchange ?? '')
  const [kind, setKind] = useState(security?.kind ?? 'share')
  const [currencyCode, setCurrencyCode] = useState(security?.currencyCode ?? '')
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
      { onSuccess: onClose },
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

function DeleteConfirm({ security, onClose }: { security: Security; onClose: () => void }) {
  const { t } = useTranslation()
  const del = useDeleteSecurity()
  return (
    <Modal opened onClose={onClose} title={t('securities.deleteTitle', { name: security.name })}>
      <Stack>
        <Text>{t('securities.deleteBody')}</Text>
        {del.isError && (
          <Alert color="red" role="alert">
            {errorText(t, del.error)}
          </Alert>
        )}
        <Group justify="flex-end">
          <Button variant="default" onClick={onClose}>
            {t('securities.cancel')}
          </Button>
          <Button
            color="red"
            loading={del.isPending}
            onClick={() =>
              del.mutate({ uid: security.uid, version: security.version }, { onSuccess: onClose })
            }
          >
            {t('securities.confirmDelete')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  )
}

/** The securities: a list with new, edit and delete (only for one with no history; others are hidden or closed). */
export function SecuritiesSection() {
  const { t } = useTranslation()
  const { data, isPending, isError, isFetching } = useSecurities()
  const [editing, setEditing] = useState<Security | 'new' | null>(null)
  const [deleting, setDeleting] = useState<Security | null>(null)
  const [showAll, setShowAll] = useState(false)

  const shown = (data ?? []).filter((s) => showAll || !(s.hidden || s.closed))
  return (
    <Stack gap="xs" component="section" aria-label={t('securities.title')}>
      <Group justify="space-between">
        <Title order={2} size="h4">
          {t('securities.title')}
        </Title>
        <Group>
          <Switch
            label={t('securities.showHidden')}
            checked={showAll}
            onChange={(e) => setShowAll(e.currentTarget.checked)}
          />
          <Button size="compact-md" onClick={() => setEditing('new')}>
            {t('securities.new')}
          </Button>
        </Group>
      </Group>
      {isError && <Alert color="red">{t('securities.failed')}</Alert>}
      {!isPending && !isError && shown.length === 0 && (
        <Text c="dimmed">{t('securities.empty')}</Text>
      )}
      {shown.length > 0 && (
        <Table>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t('securities.name')}</Table.Th>
              <Table.Th>{t('securities.symbol')}</Table.Th>
              <Table.Th>{t('securities.kind')}</Table.Th>
              <Table.Th>{t('securities.currency')}</Table.Th>
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {shown.map((s) => (
              <Table.Tr key={s.uid}>
                <Table.Td>
                  {s.name}
                  {s.hidden && (
                    <Badge ml="xs" variant="light" color="gray">
                      {t('securities.hiddenTag')}
                    </Badge>
                  )}
                  {s.closed && (
                    <Badge ml="xs" variant="light" color="gray">
                      {t('securities.closedTag')}
                    </Badge>
                  )}
                </Table.Td>
                <Table.Td>{s.symbol}</Table.Td>
                <Table.Td>{t(`securities.kinds.${s.kind}`, { defaultValue: s.kind })}</Table.Td>
                <Table.Td>{s.currencyCode}</Table.Td>
                <Table.Td>
                  <Group gap="xs" justify="flex-end">
                    <Button
                      variant="subtle"
                      size="compact-sm"
                      aria-label={t('securities.editNamed', { name: s.name })}
                      // Not while the list is being read again: the row may be out of date.
                      disabled={isFetching}
                      onClick={() => setEditing(s)}
                    >
                      {t('securities.edit')}
                    </Button>
                    {!s.hasHistory && (
                      <Button
                        variant="subtle"
                        color="red"
                        size="compact-sm"
                        aria-label={t('securities.deleteNamed', { name: s.name })}
                        disabled={isFetching}
                        onClick={() => setDeleting(s)}
                      >
                        {t('securities.delete')}
                      </Button>
                    )}
                  </Group>
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      )}
      {editing && (
        <SecurityForm
          key={editing === 'new' ? 'new' : editing.uid}
          security={editing === 'new' ? null : editing}
          onClose={() => setEditing(null)}
        />
      )}
      {deleting && <DeleteConfirm security={deleting} onClose={() => setDeleting(null)} />}
    </Stack>
  )
}
