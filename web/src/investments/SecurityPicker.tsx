import { Autocomplete, Group, Text } from '@mantine/core'
import type { AutocompleteProps } from '@mantine/core'
import { useMemo, useRef, useState } from 'react'
import type { SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import type { PickedSecurity } from './entryDraft'
import { SecurityForm } from './SecurityForm'
import { useSecurities } from './useSecurities'
import type { Security } from './useSecurities'

/** What the picker is given is already searched, and shown as it is. */
const AS_GIVEN: AutocompleteProps['filter'] = ({ options }) => options

/** The option that makes a security; the others are uids. */
const CREATE = 'new'

/** How well a security matches: a whole symbol or name first, then the start of one. */
function rank(s: Security, needle: string): number {
  const symbol = (s.symbol ?? '').toLocaleLowerCase()
  const name = s.name.toLocaleLowerCase()
  if (symbol === needle || name === needle) return 0
  if (symbol.startsWith(needle) || name.startsWith(needle)) return 1
  return symbol.includes(needle) || name.includes(needle) ? 2 : -1
}

/**
 * The securities whose name or symbol holds the text, best match first; the hidden and closed ones
 * last, and only once something is typed.
 */
export function matchSecurities(all: Security[], text: string): Security[] {
  const needle = text.trim().toLocaleLowerCase()
  const aside = (s: Security) => Number(s.hidden || s.closed)
  if (!needle) return all.filter((s) => !aside(s))
  return all
    .map((s) => ({ s, rank: rank(s, needle) }))
    .filter((m) => m.rank >= 0)
    .sort((a, b) => aside(a.s) - aside(b.s) || a.rank - b.rank)
    .map((m) => m.s)
}

export interface SecurityPickerProps {
  label: string
  text: string
  /** The one picked: while the text reads its name, all are offered. */
  picked?: PickedSecurity
  readOnly?: boolean
  /** The currency that a security made here starts with. */
  currency: string
  onText: (text: string) => void
  onPick: (security: PickedSecurity) => void
}

/** Events in the dialog stay there: React would pass them through the portal to the entry form. */
function stop(e: SyntheticEvent) {
  e.stopPropagation()
}

/**
 * Finds a security by its name or symbol. Typing picks the best match, and leaving the field keeps
 * it. One that is not there can be made.
 */
export function SecurityPicker({
  label,
  text,
  picked,
  readOnly,
  currency,
  onText,
  onPick,
}: SecurityPickerProps) {
  const { t } = useTranslation()
  const securities = useSecurities()
  const all = securities.data
  // The name the dialog starts with, while it is open.
  const [creating, setCreating] = useState<string>()
  const field = useRef<HTMLInputElement>(null)
  const query = text === picked?.name ? '' : text.trim()
  const matches = useMemo(() => matchSecurities(all ?? [], query), [all, query])
  const byUid = useMemo(() => new Map(matches.map((s) => [s.uid, s])), [matches])
  const known = matches.some((s) => s.name.toLocaleLowerCase() === query.toLocaleLowerCase())
  const offer = query && all && !known ? t('investments.entry.create', { name: query }) : undefined
  const complete = query !== '' && matches.length > 0

  const data = [
    ...matches.map((s) => ({ value: s.uid, label: s.name })),
    ...(offer ? [{ value: CREATE, label: offer }] : []),
  ]

  function pick(s: Security) {
    onPick({ uid: s.uid, name: s.name, currency: s.currencyCode })
  }

  return (
    <>
      <Autocomplete
        ref={field}
        label={label}
        value={text}
        readOnly={readOnly}
        data={data}
        filter={AS_GIVEN}
        error={securities.isError && !all ? t('securities.failed') : undefined}
        selectFirstOptionOnChange={complete}
        autoSelectOnBlur={complete}
        // Picking an option writes its label into the field: not the create option's.
        onChange={(value) => {
          if (value !== offer) onText(value)
        }}
        onOptionSubmit={(value) => {
          const s = byUid.get(value)
          if (s) pick(s)
          else setCreating(query)
        }}
        renderOption={({ option }) => {
          const s = byUid.get(option.value)
          if (!s) return offer
          const tag = s.closed ? 'closedTag' : s.hidden ? 'hiddenTag' : undefined
          return (
            <Group gap="xs">
              <span>{s.name}</span>
              {/* Not dimmed, which cannot be read on the option selected. */}
              <Text span size="xs" opacity={0.8}>
                {[s.symbol, tag && t(`securities.${tag}`)].filter(Boolean).join(' ')}
              </Text>
            </Group>
          )
        }}
      />
      {creating !== undefined && (
        <div style={{ display: 'contents' }} onKeyDown={stop} onSubmit={stop}>
          <SecurityForm
            security={null}
            start={{ name: creating, currencyCode: currency }}
            onSaved={pick}
            onClose={() => {
              setCreating(undefined)
              field.current?.focus()
            }}
          />
        </div>
      )}
    </>
  )
}
