import { ActionIcon, Alert, Button, Group, Modal, Stack, Text, TextInput } from '@mantine/core'
import { useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { parseAmount } from '../lib/amount'
import { formatMoney } from '../lib/money'
import {
  emptyLine,
  isBlankLine,
  kindOfAmount,
  NO_TARGET,
  needsOtherAmount,
  REGISTER_KINDS,
} from './draft'
import type { EntryContext, KindBySign, LineDraft, Target } from './draft'
import { TargetPicker } from './pickers'
import type { AccountSummary } from './pickers'
import classes from './Entry.module.css'

export interface SplitEditorProps {
  opened: boolean
  /** The transaction's amount as typed, and its lines. */
  amount: string
  lines: LineDraft[]
  ctx: EntryContext
  accounts: AccountSummary[]
  /** The kinds the amounts' signs suggest for a new category; a register's by default. */
  kinds?: KindBySign
  /** The lines kept (blank ones dropped) and the amount, once they add up. */
  onDone: (amount: string, lines: LineDraft[]) => void
  onClose: () => void
}

/**
 * Edits a transaction's split lines: each a category or transfer, a memo and an amount. Done is
 * accepted only when the lines add up to the amount; what is left to assign is shown as you type.
 */
export function SplitEditor({ opened, onClose, ...rest }: SplitEditorProps) {
  const { t } = useTranslation()
  // While a category is being created, Escape is for that dialog, not this one.
  const [creating, setCreating] = useState(false)
  return (
    <Modal
      opened={opened}
      onClose={onClose}
      title={t('register.entry.splitTitle')}
      size="xl"
      closeOnEscape={!creating}
    >
      {opened && <SplitLines {...rest} onClose={onClose} onCreating={setCreating} />}
    </Modal>
  )
}

function SplitLines({
  amount: initialAmount,
  lines: initialLines,
  ctx,
  accounts,
  kinds = REGISTER_KINDS,
  onDone,
  onClose,
  onCreating,
}: Omit<SplitEditorProps, 'opened'> & { onCreating: (open: boolean) => void }) {
  const { t } = useTranslation()
  const [amount, setAmount] = useState(initialAmount)
  // A split starts from the line there is, with its amount the whole amount, and a line to add to.
  const [lines, setLines] = useState<LineDraft[]>(() =>
    initialLines.length === 1
      ? [{ ...initialLines[0], amount: initialAmount }, emptyLine()]
      : initialLines,
  )
  const [error, setError] = useState<unknown>()

  const digits = ctx.minorUnits(ctx.currency)
  const total = parseAmount(amount, digits, ctx.locale)
  const assigned = lines.reduce<bigint | null>((sum, l) => {
    if (sum === null || !l.amount.trim()) return sum
    const cents = parseAmount(l.amount, digits, ctx.locale)
    return cents === null ? null : sum + BigInt(cents)
  }, 0n)
  const remaining = total !== null && assigned !== null ? BigInt(total) - assigned : null

  function update(key: string, change: (l: LineDraft) => LineDraft) {
    setLines((ls) => ls.map((l) => (l.key === key ? change(l) : l)))
  }

  function done(e: FormEvent) {
    e.preventDefault()
    const kept = lines.filter((l) => !isBlankLine(l))
    if (total === null) {
      setError(new ApiError('AMOUNT_INVALID', { field: 'amountCents' }))
      return
    }
    const bad = kept.findIndex((l) => parseAmount(l.amount, digits, ctx.locale) === null)
    if (bad >= 0) {
      setError(new ApiError('AMOUNT_INVALID', { field: `splits[${bad}].amountCents` }))
      return
    }
    if (kept.length === 0 || remaining !== 0n) {
      setError(new ApiError('SPLITS_DO_NOT_SUM'))
      return
    }
    onDone(amount, kept)
  }

  const lineLabel = (i: number, field: string) =>
    t('register.entry.lineField', { line: i + 1, field: t(`register.entry.${field}`) })

  return (
    <form onSubmit={done}>
      <Stack>
        <TextInput
          label={t('register.entry.total')}
          value={amount}
          inputMode="decimal"
          className={classes.amount}
          onChange={(e) => setAmount(e.currentTarget.value)}
        />
        {lines.map((l, i) => {
          const other = needsOtherAmount(l, ctx)
          return (
            <Group key={l.key} align="end" wrap="nowrap" gap="xs">
              <TargetPicker
                className={classes.grow}
                aria-label={lineLabel(i, 'category')}
                text={l.targetText}
                target={l.target}
                ctx={ctx}
                accounts={accounts}
                newKind={kindOfAmount(l.amount.trim() ? l.amount : amount, ctx, kinds)}
                onCreating={onCreating}
                onText={(text) =>
                  update(l.key, (x) => ({
                    ...x,
                    targetText: text,
                    target:
                      x.target.kind !== 'none' && text === x.target.label ? x.target : NO_TARGET,
                  }))
                }
                onPick={(target: Target) =>
                  update(l.key, (x) => ({
                    ...x,
                    target,
                    targetText: target.kind === 'none' ? '' : target.label,
                  }))
                }
              />
              <TextInput
                className={classes.grow}
                aria-label={lineLabel(i, 'memo')}
                value={l.memo}
                onChange={(e) => {
                  const memo = e.currentTarget.value
                  update(l.key, (x) => ({ ...x, memo }))
                }}
              />
              <TextInput
                className={classes.amount}
                aria-label={lineLabel(i, 'amount')}
                value={l.amount}
                inputMode="decimal"
                onChange={(e) => {
                  const value = e.currentTarget.value
                  update(l.key, (x) => ({ ...x, amount: value }))
                }}
              />
              {other && (
                <TextInput
                  className={classes.amount}
                  aria-label={t('register.entry.lineField', {
                    line: i + 1,
                    field: t('register.entry.otherAmount', { currency: other }),
                  })}
                  value={l.otherAmount}
                  inputMode="decimal"
                  onChange={(e) => {
                    const value = e.currentTarget.value
                    update(l.key, (x) => ({ ...x, otherAmount: value }))
                  }}
                />
              )}
              <ActionIcon
                variant="subtle"
                color="gray"
                size="lg"
                aria-label={t('register.entry.removeLine', { line: i + 1 })}
                onClick={() => setLines((ls) => ls.filter((x) => x.key !== l.key))}
              >
                {t('register.entry.removeMark')}
              </ActionIcon>
            </Group>
          )
        })}
        <Group justify="space-between">
          <Button variant="default" onClick={() => setLines((ls) => [...ls, emptyLine()])}>
            {t('register.entry.addLine')}
          </Button>
          <Text size="sm">
            {remaining === null
              ? t('register.entry.remaining')
              : t('register.entry.remainingValue', {
                  amount: formatMoney(remaining, ctx.currency, digits, ctx.locale),
                })}
          </Text>
        </Group>
        {error !== undefined && <Alert color="red">{errorText(t, error)}</Alert>}
        <Group justify="end">
          <Button variant="default" onClick={onClose}>
            {t('register.entry.cancel')}
          </Button>
          <Button type="submit">{t('register.entry.done')}</Button>
        </Group>
      </Stack>
    </form>
  )
}
