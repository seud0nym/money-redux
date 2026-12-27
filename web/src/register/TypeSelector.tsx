import { SegmentedControl } from '@mantine/core'
import { IconCheck } from '@tabler/icons-react'
import { useRef } from 'react'
import type { KeyboardEvent, Ref } from 'react'
import { useMergedRef } from '@mantine/hooks'
import { useTranslation } from 'react-i18next'
import classes from './Entry.module.css'
import { ENTRY_TYPES, typeByLetter } from './entryTypes'
import type { EntryType } from './entryTypes'

export interface TypeSelectorProps {
  /** The types' names, as keys under `register.type`. */
  names: Record<EntryType, string>
  value: EntryType
  /** Called also when the letter of the type already chosen is typed: that chooses it too. */
  onPick?: (type: EntryType) => void
  /** The element holding the choices, for {@link focusType}. */
  ref?: Ref<HTMLDivElement>
}

/** Focuses the type chosen. */
export function focusType(root: HTMLDivElement | null, options?: FocusOptions) {
  root?.querySelector<HTMLInputElement>('input:checked')?.focus(options)
}

/**
 * The transaction's type, by arrow keys or the first letter of its name. The one chosen is ticked
 * and bold as well as coloured. Read only without `onPick`.
 */
export function TypeSelector({ names, value, onPick, ref }: TypeSelectorProps) {
  const { t, i18n } = useTranslation()
  const root = useRef<HTMLDivElement>(null)
  const merged = useMergedRef(root, ref)
  const labels = Object.fromEntries(
    ENTRY_TYPES.map((type) => [type, t(`register.type.${names[type]}`)]),
  ) as Record<EntryType, string>

  function onKeyDown(e: KeyboardEvent) {
    if (!onPick || e.ctrlKey || e.metaKey || e.altKey || [...e.key].length !== 1) return
    const type = typeByLetter(e.key, value, labels, i18n.language)
    if (!type) return
    e.preventDefault()
    onPick(type)
    // The arrow keys go on from the choice that has the focus.
    root.current?.querySelector<HTMLInputElement>(`input[value="${type}"]`)?.focus()
  }

  return (
    <SegmentedControl
      ref={merged}
      className={classes.type}
      size="xs"
      aria-label={t('register.entry.type')}
      value={value}
      readOnly={!onPick}
      onChange={(type) => onPick?.(type)}
      onKeyDown={onKeyDown}
      data={ENTRY_TYPES.map((type) => ({
        value: type,
        label: (
          <span className={classes.typeName} data-chosen={type === value || undefined}>
            <IconCheck size={14} stroke={3} aria-hidden />
            {labels[type]}
          </span>
        ),
      }))}
    />
  )
}
