import { useMemo, useState } from 'react'
import type { ReactNode, RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { useAccounts } from '../accounts/useAccounts'
import type { components } from '../api/schema'
import type { MinorUnits } from '../lib/currency'
import { today } from '../lib/date'
import { useRowForm } from '../register/useRowForm'
import { activityOf } from './activities'
import { startingCash } from './cashLedgers'
import { emptyInvestmentDraft } from './entryDraft'
import { EditInvestment, InvestmentForm, ViewInvestment } from './InvestmentForm'
import type { InvestmentContext } from './InvestmentForm'
import { useDeleteInvestmentTxn, useRefreshInvestments } from './useInvestmentTxns'
import type { InvestmentTxn } from './useInvestmentTxns'

type Account = components['schemas']['AccountSummary']

export interface InvestmentPanel {
  /** Shows a row in the form, read only, asking first if that would lose what is typed there. */
  select: (row: InvestmentTxn, quietly?: boolean) => void
  /** Opens a row in the form to edit it, asking first in the same way; shows one that cannot be. */
  edit: (row: InvestmentTxn) => void
  /** Asks to delete a row; shows one that cannot be. */
  remove: (row: InvestmentTxn) => void
  /** The form and its dialogs. */
  element: ReactNode
}

/**
 * The form under an investment account's transactions: a new one, the row selected, or the row
 * being edited, as `useEntryPanel` has it for a register.
 *
 * @param show the uid of a row to show first, if it is in the list once that is read
 */
export function useInvestmentPanel(
  account: Account,
  gridRef: RefObject<HTMLDivElement | null>,
  rows: InvestmentTxn[],
  { units, locale, show }: { units?: MinorUnits; locale?: string; show?: string },
): InvestmentPanel {
  const { t } = useTranslation()
  const all = useAccounts().data?.accounts
  const accounts = useMemo(() => all ?? [], [all])
  // A new entry starts on the date of the last one saved, for runs of entries from one statement.
  const [entryDate, setEntryDate] = useState(today)
  const form = useRowForm({
    gridRef,
    rows,
    show,
    focus: !show,
    remove: useDeleteInvestmentTxn(),
    deleteQuestion: t('investments.entry.deleteConfirm'),
    refresh: useRefreshInvestments(),
    accounts,
  })
  const ctx = useMemo<InvestmentContext | undefined>(
    () => units && { account, accounts, minorUnits: units, locale },
    [account, accounts, units, locale],
  )
  const currency = account.currency ?? ''
  const cashUid = startingCash(account, accounts)

  function change(row: InvestmentTxn, action: (row: InvestmentTxn) => void) {
    if (activityOf(row.activity ?? '').entered) action(row)
    // The form then says that it cannot be changed.
    else form.select(row)
  }

  const element = ctx && (
    <>
      <div onFocus={form.onFocus}>
        {form.editing ? (
          <EditInvestment
            key={`edit-${form.editing}-${form.reloads}`}
            uid={form.editing}
            cashUid={cashUid}
            ctx={ctx}
            autoFocus
            onDirty={form.onDirty}
            onSaved={form.endEdit}
            onCancel={form.endEdit}
            onDelete={form.removeEdited}
          />
        ) : form.shown ? (
          <ViewInvestment
            row={form.shown}
            currency={currency}
            ctx={ctx}
            onNew={form.startNew}
            onEdit={form.editShown}
          />
        ) : (
          <InvestmentForm
            key={`new-${form.entries}`}
            initial={emptyInvestmentDraft(entryDate, currency, cashUid)}
            ctx={ctx}
            autoFocus={form.focusEntry}
            onDirty={form.onDirty}
            onSaved={(draft) => {
              setEntryDate(draft.postedOn)
              form.startNew()
            }}
            onCancel={form.startNew}
          />
        )}
      </div>
      {form.dialogs}
    </>
  )

  return {
    select: form.select,
    edit: (row) => change(row, form.edit),
    remove: (row) => change(row, form.remove),
    element,
  }
}
