import { Text } from '@mantine/core'
import { useHotkeys } from '@mantine/hooks'
import { useCallback, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { useMinorUnits } from '../api/useCurrencies'
import { useFormatLocale } from '../settings/FormatSettings'
import { AtTxn } from './AtTxn'
import type { Start } from './place'
import { RegisterGrid } from './RegisterGrid'
import { useEntryPanel } from './useEntryPanel'
import { ListControls, usePagedList } from './usePagedList'
import { REGISTER } from './useRegister'

/**
 * An account's transactions, opening at the newest rows or at the one that the address names, with
 * the entry row under them: a new transaction, the row selected, or the row being edited (Enter or
 * a double click on a row; Delete deletes one). A row's menu has these and more. Give it the account as its `key`, so that nothing selected, edited or typed in one
 * account's is carried into another's.
 *
 * @param newEntries whether a new transaction can be entered
 * @param onTyped told when something not yet saved is in the entry row, and when it no longer is
 */
export function Ledger(props: LedgerProps) {
  return <AtTxn uid={props.uid}>{(start) => <LedgerAt {...props} start={start} />}</AtTxn>
}

interface LedgerProps {
  uid: string
  newEntries?: boolean
  onTyped?: (uid: string, typed: boolean) => void
}

function LedgerAt({ uid, newEntries = true, onTyped, start }: LedgerProps & { start?: Start }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const minorUnits = useMinorUnits().data
  const gridRef = useRef<HTMLDivElement>(null)
  const filterRef = useRef<HTMLInputElement>(null)
  const find = () => {
    filterRef.current?.focus()
    filterRef.current?.select()
  }
  // The browser's own search would miss the rows out of view. Asked again from the filter, or from a
  // dialog, it is the browser's.
  useHotkeys(
    [
      [
        'mod+F',
        (e) => {
          const focused = document.activeElement
          if (focused === filterRef.current || focused?.closest('[role="dialog"]')) return
          e.preventDefault()
          find()
        },
        { preventDefault: false },
      ],
    ],
    [],
  )
  const at = start === 'not-found' ? undefined : start
  const list = usePagedList(REGISTER, uid, start)
  const typed = useCallback((is: boolean) => onTyped?.(uid, is), [onTyped, uid])
  const panel = useEntryPanel(uid, gridRef, list.rows, {
    focus: !at,
    newEntries,
    onTyped: typed,
    show: at?.uid,
    onFind: find,
  })
  const { currency } = list

  return (
    <>
      <ListControls controls={list.controls} search filterRef={filterRef} />
      {currency !== undefined && minorUnits && (
        <>
          <RegisterGrid
            {...list.grid}
            key={list.shownKey}
            currency={currency}
            digits={minorUnits(currency)}
            locale={locale}
            onSelect={panel.select}
            onEdit={panel.edit}
            onDelete={panel.remove}
            onMenu={panel.openMenu}
            gridRef={gridRef}
          />
          {list.empty && (
            <Text c="dimmed">{t(list.searched ? 'register.noMatches' : 'register.empty')}</Text>
          )}
        </>
      )}
      {panel.element}
    </>
  )
}
