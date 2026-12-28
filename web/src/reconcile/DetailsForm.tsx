import { Alert, Button, Fieldset, Group, Stack, Text, TextInput } from '@mantine/core'
import { useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useUnsavedDraft } from '../app/unsaved'
import { parseAmount } from '../lib/amount'
import { today } from '../lib/date'
import { formatMoney } from '../lib/money'
import { kindOfAmount, REGISTER_KINDS } from '../register/draft'
import type { EntryContext } from '../register/draft'
import { TargetPicker } from '../register/pickers'
import { statementError } from './errors'
import classes from './Reconcile.module.css'
import {
  chargesInterest,
  draftFromStatement,
  isCard,
  newDetails,
  printed,
  toInput,
} from './statement'
import type { DetailsDraft, EntryDraft, StatementDetail, StatementList } from './statement'
import { useSaveStatement } from './useStatements'

/**
 * The first screen: the statement's details. For an unfinished statement it is filled in with what
 * was entered, and continuing keeps its ticks. Mount a new one for another statement.
 */
export function DetailsForm({
  accountUid,
  kind,
  list,
  detail,
  ctx,
  onSaved,
  onReload,
}: {
  accountUid: string
  kind: string | undefined
  list: StatementList
  /** The unfinished statement, if there is one. */
  detail: StatementDetail | undefined
  ctx: EntryContext
  /** Called once the statement is saved, to go on to ticking. */
  onSaved: () => void
  /** Reads the statement afresh and starts the form again, after a stale save. */
  onReload: () => void
}) {
  const { t } = useTranslation()
  const card = isCard(kind)
  const digits = ctx.minorUnits(ctx.currency)
  const details = { kind, currency: ctx.currency, digits, locale: ctx.locale }
  // Read once: the form keeps what is typed, and saves at the version it was made from.
  const [version] = useState(detail?.statement?.version)
  const [draft, setDraft] = useState<DetailsDraft>(() =>
    detail
      ? draftFromStatement(detail, details, ctx.pathSeparator)
      : newDetails(today(), list.reconciledBalanceCents, details),
  )
  useUnsavedDraft(draft)
  const [error, setError] = useState<unknown>()
  const save = useSaveStatement(accountUid)

  // What is reconciled apart from this statement: what its opening balance should be.
  const reconciled =
    detail?.statement && detail.openingDifferenceCents != null
      ? detail.statement.openingBalanceCents - detail.openingDifferenceCents
      : list.reconciledBalanceCents
  const typed = parseAmount(draft.opening, digits, ctx.locale)
  const off = typed === null ? 0 : printed(typed, card) - reconciled
  const money = (cents: number) => formatMoney(cents, ctx.currency, digits, ctx.locale)

  function set(change: Partial<DetailsDraft>) {
    setDraft((d) => ({ ...d, ...change }))
  }

  function submit(e: FormEvent) {
    e.preventDefault()
    if (save.isPending) return
    let input
    try {
      input = toInput(draft, details)
    } catch (err) {
      setError(err)
      return
    }
    setError(undefined)
    // Not mutate's callbacks: saving a new statement replaces this form before they would run.
    save.mutateAsync({ uid: detail?.statement?.uid, version, input }).then(onSaved, setError)
  }

  function amountField(label: string, value: string, onChange: (v: string) => void) {
    return (
      <TextInput
        className={classes.amount}
        label={label}
        value={value}
        inputMode="decimal"
        onChange={(e) => onChange(e.currentTarget.value)}
      />
    )
  }

  function entryFields(which: 'fee' | 'interest', legend: string) {
    const e = draft[which]
    const update = (change: Partial<EntryDraft>) =>
      setDraft((d) => ({ ...d, [which]: { ...d[which], ...change } }))
    return (
      <Fieldset legend={legend}>
        <Group align="end" wrap="wrap">
          {amountField(t('reconcile.details.amount'), e.amount, (amount) => update({ amount }))}
          <TextInput
            type="date"
            label={t('reconcile.details.date')}
            value={e.postedOn || draft.statementOn}
            onChange={(ev) => update({ postedOn: ev.currentTarget.value })}
          />
          <TargetPicker
            label={t('reconcile.details.category')}
            text={e.targetText}
            target={e.target}
            ctx={ctx}
            // Fees and interest go to a category, never to another account.
            accounts={[]}
            newKind={
              which === 'fee' || chargesInterest(kind)
                ? 'expense'
                : kindOfAmount(e.amount, ctx, REGISTER_KINDS)
            }
            onText={(targetText) =>
              update({
                targetText,
                target:
                  e.target.kind === 'category' && targetText === e.target.label
                    ? e.target
                    : { kind: 'none' },
              })
            }
            onPick={(target) =>
              update({ target, targetText: target.kind === 'none' ? '' : target.label })
            }
          />
        </Group>
      </Fieldset>
    )
  }

  return (
    <form aria-label={t('reconcile.details.title')} onSubmit={submit}>
      <Stack className={classes.form}>
        {list.fromMoney && <Alert color="yellow">{t('reconcile.details.fromMoney')}</Alert>}
        {detail && <Text size="sm">{t('reconcile.details.unfinished')}</Text>}
        {card && <Text size="sm">{t('reconcile.details.cardHint')}</Text>}
        <Group align="end" wrap="wrap">
          <TextInput
            type="date"
            label={t('reconcile.details.statementOn')}
            value={draft.statementOn}
            autoFocus
            onChange={(e) => set({ statementOn: e.currentTarget.value })}
          />
          {amountField(t('reconcile.opening'), draft.opening, (opening) => set({ opening }))}
          {amountField(t('reconcile.closing'), draft.closing, (closing) => set({ closing }))}
        </Group>
        {off !== 0 && (
          <Alert color="yellow">
            {t('reconcile.openingDiffers', {
              difference: money(Math.abs(off)),
              reconciled: money(printed(reconciled, card)),
            })}
          </Alert>
        )}
        {card && (
          <Group align="end" wrap="wrap">
            {amountField(t('reconcile.details.minimum'), draft.minimum, (minimum) =>
              set({ minimum }),
            )}
            <TextInput
              type="date"
              label={t('reconcile.details.dueOn')}
              value={draft.dueOn}
              onChange={(e) => set({ dueOn: e.currentTarget.value })}
            />
          </Group>
        )}
        {entryFields('fee', t('reconcile.details.fee'))}
        {entryFields(
          'interest',
          t(
            chargesInterest(kind)
              ? 'reconcile.details.interestCharged'
              : 'reconcile.details.interestEarned',
          ),
        )}
        {error !== undefined && (
          <Alert color="red">
            <Group justify="space-between">
              <Text size="sm">{statementError(t, error)}</Text>
              {save.isError && (
                <Button size="xs" variant="default" onClick={onReload}>
                  {t('register.entry.reload')}
                </Button>
              )}
            </Group>
          </Alert>
        )}
        <Group>
          <Button type="submit" loading={save.isPending}>
            {t('reconcile.details.continue')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
