import { Button, Group, TextInput, Title } from '@mantine/core'
import { useEffect, useRef } from 'react'
import type { ReactNode, Ref } from 'react'
import { useTranslation } from 'react-i18next'
import {
  accountText,
  entryLines,
  kindOfAmount,
  setValue,
  shownValues,
  kindsOf,
  needsOtherAmount,
  NO_TARGET,
  pickAccount,
  pickTarget,
  typeAccount,
} from './draft'
import type { Draft, LineDraft, RegisterContext, Side, Target } from './draft'
import type { ClassificationItem } from './classified'
import { ClassificationFields } from './ClassificationFields'
import classes from './Entry.module.css'
import { typeNames } from './entryTypes'
import type { EntryType } from './entryTypes'
import { AccountPicker, PayeePicker, TargetPicker } from './pickers'
import type { AccountSummary } from './pickers'
import { TypeSelector } from './TypeSelector'
import type { PayeeItem } from './useEntry'

export interface EntryHeadProps {
  title: string
  draft: Draft
  ctx: RegisterContext
  onType?: (type: EntryType) => void
  /** Starts a new transaction, or edits the one shown: neither while one is being entered. */
  onNew?: () => void
  onEdit?: () => void
  typeRef?: Ref<HTMLDivElement>
  /** A button to put after New and Edit. */
  options?: ReactNode
}

/** The top of the entry form: what it holds, the type and the buttons that change what it holds. */
export function EntryHead({
  title,
  draft,
  ctx,
  onType,
  onNew,
  onEdit,
  typeRef,
  options,
}: EntryHeadProps) {
  const { t } = useTranslation()
  const names = typeNames(ctx.kind)
  return (
    <div className={classes.head}>
      <Title order={2} size="h5">
        {title}
      </Title>
      {names && draft.type && (
        <TypeSelector ref={typeRef} names={names} value={draft.type} onPick={onType} />
      )}
      <Group gap="xs" className={classes.buttons}>
        <Button size="xs" variant="default" disabled={!onNew} onClick={onNew}>
          {t('register.entry.new')}
        </Button>
        <Button size="xs" variant="default" disabled={!onEdit} onClick={onEdit}>
          {t('register.entry.edit')}
        </Button>
        {options}
      </Group>
    </div>
  )
}

/** What changes the fields; without it they are read only. */
export interface EntryChanges {
  accounts: AccountSummary[]
  /** A save is on its way: the fields are read only until it is answered. */
  saving: boolean
  update: (change: (d: Draft) => Draft) => void
  onPayeeText: (text: string) => void
  onPickPayee: (payee: PayeeItem) => void
  onSplit: () => void
}

export interface EntryFieldsProps {
  draft: Draft
  ctx: RegisterContext
  changes?: EntryChanges
  dateRef?: Ref<HTMLInputElement>
  /** The book's classifications, one field each. */
  classifications: ClassificationItem[]
}

/** The fields of a transaction, in the order Tab goes through them. */
export function EntryFields({ draft, ctx, changes, dateRef, classifications }: EntryFieldsProps) {
  const { t } = useTranslation()
  const loan = typeNames(ctx.kind) === undefined
  const transfer = draft.type === 'transfer'
  // Read only rather than disabled while saving: the field in use keeps the focus.
  const readOnly = !changes || changes.saving
  const lines = entryLines(draft)
  const split = lines.length > 1
  const line = lines[0]
  // Of a transaction only shown, the other side's amount is not known.
  const other = split || !changes ? undefined : needsOtherAmount(line, ctx)

  // A payee's fill can turn the entry into a transfer, or back, and take
  // away the category while it has the focus. What replaces it is filled in, so memo is next.
  const memoRef = useRef<HTMLInputElement>(null)
  const wasTransfer = useRef(transfer)
  const filled = changes !== undefined && !draft.typePicked
  useEffect(() => {
    if (wasTransfer.current === transfer) return
    wasTransfer.current = transfer
    if (filled && document.activeElement === document.body) memoRef.current?.focus()
  }, [transfer, filled])

  function setLine(change: (l: LineDraft) => LineDraft) {
    changes?.update((d) =>
      d.type === 'transfer'
        ? { ...d, transfer: change(d.transfer) }
        : { ...d, lines: [change(d.lines[0]), ...d.lines.slice(1)] },
    )
  }

  /** A field that is only text. */
  function text(field: 'postedOn' | 'number' | 'memo' | 'amount', label: string) {
    return {
      label,
      value: draft[field],
      readOnly,
      onChange: (e: { currentTarget: HTMLInputElement }) => {
        const { value } = e.currentTarget
        changes?.update((d) => ({ ...d, [field]: value }))
      },
    }
  }

  function account(side: Side) {
    const label = t(`register.entry.${side}`)
    const value = accountText(draft, side, ctx)
    if (!changes) return <TextInput key={side} label={label} value={value} readOnly />
    const own = draft.incoming === (side === 'to')
    const { target } = draft.transfer
    return (
      <AccountPicker
        key={side}
        label={label}
        readOnly={readOnly}
        text={value}
        chosen={own ? ctx.accountUid : target.kind === 'transfer' ? target.accountUid : undefined}
        ctx={ctx}
        accounts={changes.accounts}
        onText={(typed) => changes.update((d) => typeAccount(d, side, typed, ctx))}
        onPick={(uid) => changes.update((d) => pickAccount(d, side, uid, ctx))}
      />
    )
  }

  function payee() {
    const label = t(transfer ? 'register.entry.payTo' : 'register.entry.payee')
    if (!changes) return <TextInput key="payee" label={label} value={draft.payeeText} readOnly />
    return (
      // By key, so that it keeps the focus when the fields about it change.
      <PayeePicker
        key="payee"
        label={label}
        readOnly={readOnly}
        text={draft.payeeText}
        pickedName={draft.payeeUid ? draft.payeeName : undefined}
        onText={changes.onPayeeText}
        onPick={changes.onPickPayee}
      />
    )
  }

  function category(): ReactNode {
    const label = t('register.entry.category')
    if (split || !changes) {
      return (
        <TextInput
          key="category"
          label={label}
          value={
            split ? t('register.entry.splitSummary', { count: lines.length }) : line.targetText
          }
          readOnly
          onClick={changes?.onSplit}
        />
      )
    }
    return (
      <TargetPicker
        key="category"
        label={label}
        readOnly={readOnly}
        text={line.targetText}
        target={line.target}
        ctx={ctx}
        // A transfer is a type of its own, but in a loan, which has no types.
        accounts={loan ? changes.accounts : NO_ACCOUNTS}
        newKind={kindOfAmount(draft.amount, ctx, kindsOf(draft.type))}
        onText={(typed) =>
          setLine((l) => ({
            ...l,
            targetText: typed,
            target: l.target.kind !== 'none' && typed === l.target.label ? l.target : NO_TARGET,
          }))
        }
        onPick={(target: Target) => setLine((l) => pickTarget(l, target, ctx))}
      />
    )
  }

  return (
    <>
      <div
        className={classes.entry}
        data-form={transfer ? 'transfer' : loan ? 'loan' : undefined}
        data-shown={!changes || undefined}
      >
        <TextInput ref={dateRef} type="date" {...text('postedOn', t('register.entry.date'))} />
        <TextInput
          {...text('number', t(loan ? 'register.entry.paymentNumber' : 'register.entry.number'))}
        />
        {transfer ? [account('from'), account('to'), payee()] : [payee(), category()]}
        <TextInput ref={memoRef} {...text('memo', t('register.entry.memo'))} />
        <TextInput
          className={classes.amount}
          inputMode="decimal"
          {...text('amount', t(loan ? 'register.entry.principal' : 'register.entry.amount'))}
        />
      </div>
      {other && (
        <Group justify="end">
          <TextInput
            className={classes.amount}
            label={t('register.entry.otherAmount', { currency: other })}
            value={line.otherAmount}
            readOnly={readOnly}
            inputMode="decimal"
            onChange={(e) => {
              const otherAmount = e.currentTarget.value
              setLine((l) => ({ ...l, otherAmount }))
            }}
          />
        </Group>
      )}
      <ClassificationFields
        classifications={classifications}
        values={shownValues(draft)}
        pathSeparator={ctx.pathSeparator}
        readOnly={changes?.saving}
        onChange={changes && ((uid, value) => changes.update((d) => setValue(d, uid, value)))}
      />
    </>
  )
}

const NO_ACCOUNTS: AccountSummary[] = []
