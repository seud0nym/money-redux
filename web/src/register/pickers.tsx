import { Autocomplete } from '@mantine/core'
import type { AutocompleteProps } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import type { components } from '../api/schema'
import { CreateCategory } from './CreateCategory'
import type { EntryContext, RegisterContext, Target } from './draft'
import { useCategorySearch, usePayeeSearch } from './useEntry'
import type { CategoryKind, PayeeItem } from './useEntry'

export type AccountSummary = components['schemas']['AccountSummary']

/** How long typing pauses before a picker searches. */
const DEBOUNCE_MS = 120

/** What the picker is given is already searched, and shown as it is. */
const SERVER_FILTERED: AutocompleteProps['filter'] = ({ options }) => options

type InputProps = Omit<
  AutocompleteProps,
  'data' | 'value' | 'onChange' | 'onOptionSubmit' | 'filter' | 'onBlur'
>

export interface PayeePickerProps extends InputProps {
  text: string
  /** The name of the payee picked, if any: while the text reads it, all payees are offered. */
  pickedName?: string
  onText: (text: string) => void
  onPick: (payee: PayeeItem) => void
}

/**
 * Payee entry: type to search names and aliases, pick one, or type a new name (created on save).
 * Leaving the field with exactly a listed payee's name picks it.
 */
export function PayeePicker({ text, pickedName, onText, onPick, ...rest }: PayeePickerProps) {
  const query = text === pickedName ? '' : text.trim()
  const [debounced] = useDebouncedValue(query, DEBOUNCE_MS)
  const payees = usePayeeSearch(debounced).data
  const data = useMemo(
    () => (payees ?? []).map((p) => ({ value: p.uid ?? '', label: p.name ?? '' })),
    [payees],
  )

  function pick(uid: string) {
    const payee = payees?.find((p) => p.uid === uid)
    if (payee) onPick(payee)
  }

  function onBlur() {
    if (text === pickedName || !text.trim()) return
    const needle = text.trim().toLocaleLowerCase()
    const exact = payees?.find((p) => (p.name ?? '').toLocaleLowerCase() === needle)
    if (exact) onPick(exact)
  }

  return (
    <Autocomplete
      {...rest}
      value={text}
      data={data}
      filter={SERVER_FILTERED}
      onChange={onText}
      onOptionSubmit={pick}
      onBlur={onBlur}
    />
  )
}

/** Whether an account is offered at an end of a transfer: open, and not an investment account. */
export function takesTransfers(a: AccountSummary): boolean {
  return Boolean(a.uid) && !a.closed && a.kind !== 'investment'
}

export interface AccountPickerProps extends InputProps {
  text: string
  /** The account chosen, if any: while the text reads its name, all accounts are offered. */
  chosen?: string
  ctx: RegisterContext
  /** Every account; the open ones that are not investment accounts are offered. */
  accounts: AccountSummary[]
  onText: (text: string) => void
  onPick: (accountUid: string) => void
}

/** One end of a transfer: typing picks the first account that matches, and leaving keeps it. */
export function AccountPicker({
  text,
  chosen,
  ctx,
  accounts,
  onText,
  onPick,
  ...rest
}: AccountPickerProps) {
  const data = useMemo(() => {
    const all = chosen !== undefined && text === ctx.accountName(chosen)
    const needle = all ? '' : text.trim().toLocaleLowerCase(ctx.locale)
    return accounts
      .filter(
        (a) => takesTransfers(a) && (a.name ?? '').toLocaleLowerCase(ctx.locale).includes(needle),
      )
      .map((a) => ({ value: a.uid ?? '', label: a.name ?? '' }))
  }, [text, chosen, ctx, accounts])
  const complete = text.trim() !== '' && data.length > 0
  return (
    <Autocomplete
      {...rest}
      value={text}
      data={data}
      filter={SERVER_FILTERED}
      selectFirstOptionOnChange={complete}
      autoSelectOnBlur={complete}
      onChange={onText}
      onOptionSubmit={onPick}
    />
  )
}

export interface TargetPickerProps extends InputProps {
  text: string
  target: Target
  ctx: EntryContext
  /** Every account; the open ones other than this one, and not investment accounts, are offered. */
  accounts: AccountSummary[]
  /** The kind a category created from here starts with, from the sign of the amount. */
  newKind: CategoryKind
  onText: (text: string) => void
  onPick: (target: Target) => void
  /** Told when the dialog creating a category opens and closes. */
  onCreating?: (open: boolean) => void
}

/** The option that creates a category; the others are keyed `c:` or `a:`. */
const CREATE = 'new'

/** The search a category path's text makes: its names joined by ":", as the server matches them. */
export function pathQuery(text: string, separator: string): string {
  return text
    .split(separator.trim() || separator)
    .map((s) => s.trim())
    .join(':')
}

/**
 * Category entry: a category, found by any part of its path, or a transfer to another account.
 * Typing picks the first match, and leaving the field keeps it, so the list is the only source.
 * When no category matches, one can be created.
 */
export function TargetPicker({
  text,
  target,
  ctx,
  accounts,
  newKind,
  onText,
  onPick,
  onCreating,
  ...rest
}: TargetPickerProps) {
  const { t } = useTranslation()
  // The name the create dialog starts with, while it is open.
  const [creating, setCreating] = useState<string>()
  const query = target.kind !== 'none' && text === target.label ? '' : text.trim()
  const [debounced] = useDebouncedValue(query, DEBOUNCE_MS)
  const search = useCategorySearch(pathQuery(debounced, ctx.pathSeparator))
  const categories = search.data

  // Until the search for the text typed answers, the last answer is shown, narrowed to the text by
  // the server's own rule, so that what Tab picks always matches what was typed.
  const matching = useMemo(() => {
    const needle = pathQuery(query, ctx.pathSeparator).toLowerCase()
    return (categories ?? []).filter((c) => (c.path ?? []).join(':').toLowerCase().includes(needle))
  }, [categories, query, ctx.pathSeparator])

  const transfers = useMemo(() => {
    const needle = query.toLocaleLowerCase(ctx.locale)
    return accounts.filter(
      (a) =>
        a.uid &&
        a.uid !== ctx.accountUid &&
        !a.closed &&
        a.kind !== 'investment' &&
        (ctx.canTransfer?.(a.uid, ctx.currency) ?? true) &&
        (!needle ||
          (a.name ?? '').toLocaleLowerCase(ctx.locale).includes(needle) ||
          ctx.transferLabel(a.uid).toLocaleLowerCase(ctx.locale).includes(needle)),
    )
  }, [accounts, query, ctx])

  const targets = useMemo(() => {
    const out = new Map<string, Target>()
    for (const c of matching) {
      if (!c.uid) continue
      out.set(`c:${c.uid}`, {
        kind: 'category',
        uid: c.uid,
        label: (c.path ?? [c.name ?? '']).join(ctx.pathSeparator),
      })
    }
    for (const a of transfers) {
      out.set(`a:${a.uid}`, {
        kind: 'transfer',
        accountUid: a.uid ?? '',
        label: ctx.transferLabel(a.uid ?? ''),
      })
    }
    return out
  }, [matching, transfers, ctx])
  // Offered only once the server has answered for the text as typed.
  const answered = debounced === query && !!categories && !search.isPlaceholderData
  const createLabel =
    query && answered && matching.length === 0
      ? t('register.category.offer', { name: text.trim() })
      : undefined

  const data = useMemo(() => {
    const out = [...targets].map(([value, target]) => ({
      value,
      label: target.kind === 'none' ? '' : target.label,
    }))
    if (createLabel) out.push({ value: CREATE, label: createLabel })
    return out
  }, [targets, createLabel])

  function setDialog(name: string | undefined) {
    setCreating(name)
    onCreating?.(name !== undefined)
  }

  function pick(value: string) {
    if (value === CREATE) {
      // Of "Parent:Child" as typed, the name is the last part; the parent is chosen in the dialog.
      const parts = pathQuery(text, ctx.pathSeparator).split(':')
      setDialog(parts[parts.length - 1])
      return
    }
    const target = targets.get(value)
    if (target) onPick(target)
  }

  // Leaving the field completes a match, never opens the create dialog.
  const complete = text.trim() !== '' && targets.size > 0

  return (
    <>
      <Autocomplete
        {...rest}
        value={text}
        data={data}
        filter={SERVER_FILTERED}
        // Completes a search, but leaves a cleared field uncategorised.
        selectFirstOptionOnChange={complete}
        autoSelectOnBlur={complete}
        // Picking an option writes its label into the field: not the create option's.
        onChange={(value) => {
          if (value !== createLabel) onText(value)
        }}
        onOptionSubmit={pick}
      />
      {creating !== undefined && (
        <CreateCategory
          name={creating}
          kind={newKind}
          pathSeparator={ctx.pathSeparator}
          onClose={() => setDialog(undefined)}
          onCreated={(c) => {
            setDialog(undefined)
            onPick({
              kind: 'category',
              uid: c.uid ?? '',
              label: (c.path ?? [c.name ?? '']).join(ctx.pathSeparator),
            })
          }}
        />
      )}
    </>
  )
}
