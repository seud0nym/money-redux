import {
  Alert,
  Autocomplete,
  Button,
  Group,
  Modal,
  Select,
  Stack,
  Text,
  TextInput,
} from '@mantine/core'
import type { UseQueryResult } from '@tanstack/react-query'
import { useState } from 'react'
import type { FormEvent, SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import type {
  Classified,
  ClassificationItem,
  ClassificationValueItem,
  ClassValue,
} from './classified'
import classes from './Entry.module.css'
import { pathQuery } from './pickers'
import { useCreateValue } from './useEntry'

/** How many matches a field shows. */
const LIMIT = 20

/** The option that creates a value; the others are keyed by their uid. */
const CREATE = 'new'

export interface ClassificationFieldsProps {
  classifications: ClassificationItem[]
  values: Classified | undefined
  /** What applies where there is no value of its own: shown as the placeholder. */
  inherited?: Classified
  pathSeparator: string
  /** The split line the fields are for, which names them. */
  line?: number
  /** Read only for now, as while saving: each field stays the picker it was, with its focus. */
  readOnly?: boolean
  /** Without it the fields are read only. */
  onChange?: (classificationUid: string, value: ClassValue | undefined) => void
  /** Told when the dialog creating a value opens and closes. */
  onCreating?: (open: boolean) => void
}

/** One field for each classification of the book; nothing when it has none. */
export function ClassificationFields({
  classifications,
  values,
  inherited,
  pathSeparator,
  line,
  readOnly,
  onChange,
  onCreating,
}: ClassificationFieldsProps) {
  const { t } = useTranslation()
  if (classifications.length === 0) return null
  return (
    <div className={classes.classifications}>
      {classifications.map((c) => {
        const uid = c.uid ?? ''
        const name = c.name ?? ''
        const value = values?.[uid]
        const label =
          line === undefined
            ? { label: name }
            : { 'aria-label': t('register.entry.lineField', { line, field: name }) }
        const placeholder = inherited?.[uid]?.label ?? (line === undefined ? undefined : name)
        return onChange ? (
          <ValuePicker
            key={uid}
            {...label}
            placeholder={placeholder}
            readOnly={readOnly}
            classification={c}
            value={value}
            pathSeparator={pathSeparator}
            onChange={(next) => onChange(uid, next)}
            onCreating={onCreating}
          />
        ) : (
          <TextInput key={uid} {...label} value={value?.text ?? ''} readOnly />
        )
      })}
    </div>
  )
}

/** Says that the classifications could not be read, so their fields are missing. */
export function ClassificationsFailed({ query }: { query: UseQueryResult<unknown> }) {
  const { t } = useTranslation()
  if (!query.isError || query.data !== undefined) return null
  return (
    <Alert color="red">
      <Group justify="space-between">
        <Text size="sm">{t('register.classification.failed')}</Text>
        <Button size="xs" variant="default" onClick={() => void query.refetch()}>
          {t('register.retry')}
        </Button>
      </Group>
    </Alert>
  )
}

const joined = (v: ClassificationValueItem) => (v.path ?? []).join(':').toLowerCase()

interface ValuePickerProps {
  classification: ClassificationItem
  value: ClassValue | undefined
  pathSeparator: string
  label?: string
  'aria-label'?: string
  placeholder?: string
  readOnly?: boolean
  onChange: (value: ClassValue | undefined) => void
  onCreating?: (open: boolean) => void
}

/**
 * A value found by any part of its path. Typing picks the first match, and leaving the field keeps
 * it. When none matches, one can be created. Clearing the field removes the value.
 */
function ValuePicker({
  classification,
  value,
  pathSeparator,
  onChange,
  onCreating,
  ...rest
}: ValuePickerProps) {
  const { t } = useTranslation()
  // The name the create dialog starts with, while it is open.
  const [creating, setCreating] = useState<string>()
  const text = value?.text ?? ''
  const chosen = value?.uid !== undefined && text === value.label
  const query = chosen ? '' : text.trim()
  const needle = pathQuery(query, pathSeparator).toLowerCase()
  const matching = (classification.values ?? []).filter((v) => joined(v).includes(needle))
  const labelOf = (v: ClassificationValueItem) => (v.path ?? [v.name ?? '']).join(pathSeparator)
  const createLabel =
    query && matching.length === 0
      ? t('register.classification.offer', {
          name: text.trim(),
          classification: classification.name ?? '',
        })
      : undefined
  const data = matching.slice(0, LIMIT).map((v) => ({ value: v.uid ?? '', label: labelOf(v) }))
  if (createLabel) data.push({ value: CREATE, label: createLabel })

  function choose(v: ClassificationValueItem) {
    const label = labelOf(v)
    onChange({ uid: v.uid ?? '', label, text: label })
  }

  function setDialog(name: string | undefined) {
    setCreating(name)
    onCreating?.(name !== undefined)
  }

  function pick(uid: string) {
    if (uid === CREATE) {
      // Of "Parent:Child" as typed, the name is the last part; the parent is chosen in the dialog.
      const parts = pathQuery(text, pathSeparator).split(':')
      setDialog(parts[parts.length - 1])
      return
    }
    const found = matching.find((v) => v.uid === uid)
    if (found) choose(found)
  }

  // Leaving the field completes a match, never opens the create dialog.
  const complete = text.trim() !== '' && matching.length > 0

  return (
    <>
      <Autocomplete
        {...rest}
        value={text}
        data={data}
        filter={({ options }) => options}
        selectFirstOptionOnChange={complete}
        autoSelectOnBlur={complete}
        // Picking an option writes its label into the field: not the create option's.
        onChange={(typed) => {
          if (typed === createLabel || typed === text) return
          // A value's whole path chooses it. Picking an option also writes its label here.
          const exact = classification.values?.find((v) => labelOf(v) === typed)
          if (exact) choose(exact)
          else onChange(typed ? { label: '', text: typed } : undefined)
        }}
        onOptionSubmit={pick}
      />
      {creating !== undefined && (
        <CreateValue
          name={creating}
          classification={classification}
          pathSeparator={pathSeparator}
          onClose={() => setDialog(undefined)}
          onCreated={(v) => {
            setDialog(undefined)
            choose(v)
          }}
        />
      )}
    </>
  )
}

/** Events in the dialog stay there: React would pass them through the portal to the entry form. */
function stop(e: SyntheticEvent) {
  e.stopPropagation()
}

interface CreateValueProps {
  name: string
  classification: ClassificationItem
  pathSeparator: string
  onCreated: (value: ClassificationValueItem) => void
  onClose: () => void
}

/** A dialog to create a value from its field: its name and optional parent. */
function CreateValue(props: CreateValueProps) {
  const { t } = useTranslation()
  return (
    <div style={{ display: 'contents' }} onKeyDown={stop} onSubmit={stop}>
      <Modal
        opened
        onClose={props.onClose}
        title={t('register.classification.title', {
          classification: props.classification.name ?? '',
        })}
      >
        <ValueForm {...props} />
      </Modal>
    </div>
  )
}

function ValueForm({
  name: initialName,
  classification,
  pathSeparator,
  onCreated,
  onClose,
}: CreateValueProps) {
  const { t } = useTranslation()
  const [name, setName] = useState(initialName)
  const [parentUid, setParentUid] = useState<string | null>(null)
  const create = useCreateValue()
  const options = (classification.values ?? []).map((v) => ({
    value: v.uid ?? '',
    label: (v.path ?? []).join(pathSeparator),
  }))

  function submit(e: FormEvent) {
    e.preventDefault()
    e.stopPropagation()
    if (create.isPending) return
    create.mutate(
      {
        classificationUid: classification.uid ?? '',
        name: name.trim(),
        parentUid: parentUid ?? undefined,
      },
      { onSuccess: onCreated },
    )
  }

  return (
    <form onSubmit={submit}>
      <Stack>
        <TextInput
          label={t('register.classification.name')}
          value={name}
          data-autofocus
          onChange={(e) => setName(e.currentTarget.value)}
        />
        <Select
          label={t('register.classification.parent')}
          placeholder={t('register.classification.noParent')}
          searchable
          clearable
          data={options}
          value={parentUid}
          onChange={setParentUid}
        />
        {create.error && <Alert color="red">{errorText(t, create.error)}</Alert>}
        <Group justify="end">
          <Button variant="default" onClick={onClose}>
            {t('register.entry.cancel')}
          </Button>
          <Button type="submit" loading={create.isPending}>
            {t('register.classification.create')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
