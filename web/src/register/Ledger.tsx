import { Text } from '@mantine/core'
import { useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { useMinorUnits } from '../api/useCurrencies'
import { useFormatLocale } from '../settings/FormatSettings'
import { RegisterGrid } from './RegisterGrid'
import { useEntryPanel } from './useEntryPanel'
import { ListControls, usePagedList } from './usePagedList'
import { REGISTER } from './useRegister'

/**
 * An account's transactions, opening at the newest rows, with the entry row under them: a new
 * transaction, the row selected, or the row being edited (Enter or a double click on a row; Delete
 * deletes one). Give it the account as its `key`, so that nothing selected, edited or typed in one
 * account's is carried into another's.
 *
 * @param newEntries whether a new transaction can be entered
 */
export function Ledger({ uid, newEntries = true }: { uid: string; newEntries?: boolean }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const minorUnits = useMinorUnits().data
  const gridRef = useRef<HTMLDivElement>(null)
  const list = usePagedList(REGISTER, uid)
  const panel = useEntryPanel(uid, gridRef, list.rows, { focus: true, newEntries })
  const { currency } = list

  return (
    <>
      <ListControls controls={list.controls} search />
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
