import { Autocomplete } from '@mantine/core'
import type { AutocompleteProps } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useMemo } from 'react'
import type { components } from '../api/schema'
import type { EntryContext, Target } from './draft'
import { useCategorySearch, usePayeeSearch } from './useEntry'
import type { PayeeItem } from './useEntry'

export type AccountSummary = components['schemas']['AccountSummary']

/** How long typing pauses before a picker searches. */
const DEBOUNCE_MS = 120

/** The server searches; the picker shows its answers as they are. */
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

export interface TargetPickerProps extends InputProps {
  text: string
  target: Target
  ctx: EntryContext
  /** Every account; the open ones other than this one, and not investment accounts, are offered. */
  accounts: AccountSummary[]
  onText: (text: string) => void
  onPick: (target: Target) => void
}

/** The search a category path's text makes: its names joined by ":", as the server matches them. */
function pathQuery(text: string, separator: string): string {
  return text
    .split(separator.trim() || separator)
    .map((s) => s.trim())
    .join(':')
}

/**
 * Category entry: a category, found by any part of its path, or a transfer to another account.
 * Typing picks the first match, and leaving the field keeps it, so the list is the only source.
 */
export function TargetPicker({
  text,
  target,
  ctx,
  accounts,
  onText,
  onPick,
  ...rest
}: TargetPickerProps) {
  const query = target.kind !== 'none' && text === target.label ? '' : text.trim()
  const [debounced] = useDebouncedValue(query, DEBOUNCE_MS)
  const categories = useCategorySearch(pathQuery(debounced, ctx.pathSeparator)).data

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
        currency: ctx.currencyOf(a.uid ?? ''),
      })
    }
    return out
  }, [matching, transfers, ctx])
  const data = useMemo(
    () => [...targets].map(([value, t]) => ({ value, label: t.kind === 'none' ? '' : t.label })),
    [targets],
  )

  function pick(value: string) {
    const t = targets.get(value)
    if (t) onPick(t)
  }

  return (
    <Autocomplete
      {...rest}
      value={text}
      data={data}
      filter={SERVER_FILTERED}
      // Completes a search, but leaves a cleared field uncategorised.
      selectFirstOptionOnChange={text.trim() !== ''}
      autoSelectOnBlur={text.trim() !== ''}
      onChange={onText}
      onOptionSubmit={pick}
    />
  )
}
