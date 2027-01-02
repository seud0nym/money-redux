import {
  Alert,
  Anchor,
  Button,
  Group,
  Modal,
  NativeSelect,
  Stack,
  Text,
  TextInput,
} from '@mantine/core'
import { useState } from 'react'
import type { FormEvent, ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { ApiError, errorText } from '../api/errors'
import type { Bill } from '../bills/useBills'
import { formatAmountInput, parseAmount } from '../lib/amount'
import { dateFormatter, today } from '../lib/date'
import { addCents, formatMoney } from '../lib/money'
import { newUid } from '../lib/uid'
import type { EntryContext } from '../register/draft'
import type { AccountSummary } from '../register/pickers'
import { useSaveTxn } from '../register/useEntry'
import { useCardPayment, usePayByBill } from './useCardPayment'

interface Props {
  statementUid: string
  accounts: AccountSummary[]
  /** Of the card. */
  ctx: EntryContext
}

/**
 * Offers to pay a card after its statement is finished (docs/schema-design.md, D22): now, through
 * the scheduled bill that pays it or as a transfer, or later, which does nothing.
 */
export function PayCard(props: Props) {
  const { t } = useTranslation()
  const offer = useCardPayment(props.statementUid)
  const [state, setState] = useState<'ask' | 'later' | 'paid'>('ask')
  // What the open dialog shows: fixed until the user asks to check again.
  const [review, setReview] = useState<Review>()
  // The last check failed: what was offered before is not to be taken as current.
  const [checkError, setCheckError] = useState<unknown>(null)
  const { ctx } = props

  /** Opens the dialog, or reviews afresh, from what is offered now. */
  async function check() {
    setCheckError(null)
    const { data, isError, error } = await offer.refetch()
    // A failed read still carries the earlier offer: nothing is opened or reset from it.
    if (isError) {
      setCheckError(error)
    } else if (data) {
      setReview((old) => ({
        bill: data.bill ?? null,
        amountCents: data.amountCents,
        number: (old?.number ?? 0) + 1,
      }))
    }
  }

  if (state === 'later') return null
  if (state === 'paid') return <Alert color="green">{t('reconcile.pay.recorded')}</Alert>
  if (offer.isError && !offer.data) {
    return (
      <Alert color="red">
        <Group justify="space-between">
          <Text size="sm">{errorText(t, offer.error)}</Text>
          <Button size="xs" variant="default" onClick={() => void offer.refetch()}>
            {t('register.retry')}
          </Button>
        </Group>
      </Alert>
    )
  }
  if (!offer.data) return null
  const { amountCents } = offer.data
  if (amountCents === 0) return <Alert>{t('reconcile.pay.nothing')}</Alert>
  return (
    <Alert title={t('reconcile.pay.title')}>
      <Stack gap="xs" align="flex-start">
        {amountCents != null && (
          <Text size="sm">
            {t('reconcile.pay.amountDue', {
              amount: formatMoney(
                amountCents,
                ctx.currency,
                ctx.minorUnits(ctx.currency),
                ctx.locale,
              ),
            })}
          </Text>
        )}
        <Group gap="xs">
          <Button onClick={() => void check()}>{t('reconcile.pay.now')}</Button>
          <Button variant="default" onClick={() => setState('later')}>
            {t('reconcile.pay.later')}
          </Button>
        </Group>
        {checkError != null && !review && (
          <Text size="sm" c="red" role="alert">
            {errorText(t, checkError)}
          </Text>
        )}
      </Stack>
      <Modal
        opened={review !== undefined}
        onClose={() => setReview(undefined)}
        title={t('reconcile.pay.title')}
        closeButtonProps={{ 'aria-label': t('register.entry.close') }}
      >
        {review && (
          <Payment
            key={review.number}
            {...props}
            review={review}
            // A lost answer may have entered it already, and the next one must not be entered
            // for it: nothing is recorded until the user has seen what is offered now.
            changed={billKey(offer.data.bill) !== billKey(review.bill)}
            checkError={checkError}
            onCheck={() => void check()}
            onClose={() => setReview(undefined)}
            onPaid={() => setState('paid')}
          />
        )}
      </Modal>
    </Alert>
  )
}

interface Review {
  bill: Bill | null
  amountCents: number | null | undefined
  /** Counts the reviews, so each starts afresh. */
  number: number
}

function billKey(bill: Bill | null | undefined): string {
  return bill ? `${bill.scheduleUid}:${bill.occurrenceOn}:${bill.version}` : ''
}

interface PaymentProps extends Props {
  review: Review
  changed: boolean
  checkError: unknown
  onCheck: () => void
  onClose: () => void
  onPaid: () => void
}

function Payment(props: PaymentProps) {
  const { bill } = props.review
  return bill ? <BillPayment {...props} bill={bill} /> : <TransferPayment {...props} />
}

/** The amount and date typed; null until typed, so that what is offered shows. */
function useDetails(props: PaymentProps, defaultOn: string) {
  const { ctx } = props
  const { amountCents } = props.review
  const digits = ctx.minorUnits(ctx.currency)
  const [amount, setAmount] = useState<string | null>(null)
  const [postedOn, setPostedOn] = useState<string | null>(null)
  const shownAmount =
    amount ?? (amountCents == null ? '' : formatAmountInput(amountCents, digits, ctx.locale))
  const shownOn = postedOn ?? defaultOn
  /** What to send; throws an {@link ApiError} naming what is wrong. */
  function read() {
    if (!shownOn) throw new ApiError('DATE_REQUIRED', { field: 'postedOn' })
    const cents = parseAmount(shownAmount, digits, ctx.locale)
    if (cents === null || cents <= 0) {
      throw new ApiError('AMOUNT_INVALID', { field: 'amountCents' })
    }
    return { cents, postedOn: shownOn }
  }
  return { amount: shownAmount, setAmount, postedOn: shownOn, setPostedOn, read }
}

function PaymentForm({
  details,
  error,
  pending,
  disabled,
  changed,
  checkError,
  onCheck,
  onSubmit,
  onClose,
  children,
}: {
  changed: boolean
  checkError: unknown
  onCheck: () => void
  details: ReturnType<typeof useDetails>
  error: unknown
  pending: boolean
  disabled?: boolean
  onSubmit: () => void
  onClose: () => void
  children: ReactNode
}) {
  const { t } = useTranslation()
  function submit(e: FormEvent) {
    e.preventDefault()
    if (!pending && !disabled && !changed) onSubmit()
  }
  return (
    <form onSubmit={submit}>
      <Stack>
        {children}
        <TextInput
          type="date"
          label={t('register.entry.date')}
          value={details.postedOn}
          onChange={(e) => details.setPostedOn(e.currentTarget.value)}
        />
        <TextInput
          label={t('register.entry.amount')}
          value={details.amount}
          inputMode="decimal"
          data-autofocus
          onChange={(e) => details.setAmount(e.currentTarget.value)}
        />
        {error != null && (
          <Alert color="red" role="alert">
            {errorText(t, error)}
          </Alert>
        )}
        {checkError != null && (
          <Alert color="red" role="alert">
            {errorText(t, checkError)}
          </Alert>
        )}
        {changed && (
          <Alert color="yellow">
            <Stack gap="xs" align="flex-start">
              <Text size="sm">{t('reconcile.pay.changed')}</Text>
              <Button size="xs" variant="default" onClick={onCheck}>
                {t('reconcile.pay.checkAgain')}
              </Button>
            </Stack>
          </Alert>
        )}
        <Group justify="end">
          <Button variant="default" onClick={onClose}>
            {t('register.entry.cancel')}
          </Button>
          <Button type="submit" loading={pending} disabled={disabled || changed}>
            {t('reconcile.pay.record')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}

/** Enters the scheduled bill that pays the card, with the date and amount reviewed. */
function BillPayment({ bill, ...props }: PaymentProps & { bill: Bill }) {
  const { t } = useTranslation()
  const { ctx } = props
  const details = useDetails(props, bill.dueOn ?? '')
  const pay = usePayByBill(props.statementUid)
  const [error, setError] = useState<unknown>()
  const money = (cents: bigint | number) =>
    formatMoney(cents, ctx.currency, ctx.minorUnits(ctx.currency), ctx.locale)
  // The card's own schedule takes the money from the account its line names.
  const own = bill.accountUid === ctx.accountUid
  const from = own ? bill.lines?.[0]?.transferAccountName : bill.accountName
  const otherLines = (bill.lines ?? []).filter(
    (l) => !own && l.transferAccountUid !== ctx.accountUid,
  )
  // Signed as the bill's account sees them: money out of it is negative.
  const otherCents = otherLines.reduce<bigint | number>(
    (sum, l) => addCents(sum, -l.amountCents),
    0n,
  )

  function submit() {
    setError(undefined)
    let read
    try {
      read = details.read()
    } catch (err) {
      setError(err)
      return
    }
    pay.mutate(
      { bill, cardUid: ctx.accountUid, ...read },
      { onSuccess: props.onPaid, onError: setError },
    )
  }

  return (
    <PaymentForm
      details={details}
      error={error}
      pending={pay.isPending}
      disabled={!bill.linesMatch}
      changed={props.changed}
      checkError={props.checkError}
      onCheck={props.onCheck}
      onSubmit={submit}
      onClose={props.onClose}
    >
      <Text size="sm">
        {t('reconcile.pay.bill', { date: dateFormatter(ctx.locale)(bill.dueOn ?? '') })}
      </Text>
      {bill.payeeName && (
        <Text size="sm">{t('reconcile.pay.payee', { name: bill.payeeName })}</Text>
      )}
      <Text size="sm">{t('reconcile.pay.from', { account: from ?? '' })}</Text>
      {otherLines.length > 0 && (
        <Text size="sm">{t('reconcile.pay.otherLines', { amount: money(otherCents) })}</Text>
      )}
      {!bill.linesMatch && (
        <Alert color="yellow">
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{t('bills.splitsMismatch')}</Text>
            <Anchor component={Link} to="/bills">
              {t('bills.title')}
            </Anchor>
          </Stack>
        </Alert>
      )}
    </PaymentForm>
  )
}

/** A transfer to the card from an account the user picks. */
function TransferPayment(props: PaymentProps) {
  const { t } = useTranslation()
  const { ctx, accounts } = props
  const details = useDetails(props, today())
  const sources = accounts.filter(
    (a) =>
      a.uid !== ctx.accountUid &&
      a.currency === ctx.currency &&
      !a.closed &&
      !a.valueOnly &&
      a.kind !== 'investment',
  )
  const [from, setFrom] = useState('')
  // Made once, so a save sent again after a lost answer does not make a second transaction.
  const [uid] = useState(newUid)
  const save = useSaveTxn(from)
  const [error, setError] = useState<unknown>()

  function submit() {
    setError(undefined)
    let read
    try {
      if (!from) throw new ApiError('TARGET_UNKNOWN', { field: 'accountUid' })
      read = details.read()
    } catch (err) {
      setError(err)
      return
    }
    save.mutate(
      {
        input: {
          uid,
          postedOn: read.postedOn,
          number: null,
          payeeUid: null,
          newPayeeName: null,
          memo: null,
          amountCents: -read.cents,
          currencyCode: ctx.currency,
          clearedState: 'uncleared',
          voided: false,
          splits: [
            {
              uid: null,
              amountCents: -read.cents,
              categoryUid: null,
              memo: null,
              transferAccountUid: ctx.accountUid,
              transferAmountCents: null,
              transferCurrencyCode: null,
            },
          ],
        },
      },
      { onSuccess: props.onPaid, onError: setError },
    )
  }

  return (
    <PaymentForm
      details={details}
      error={error}
      pending={save.isPending}
      disabled={!from}
      changed={props.changed}
      checkError={props.checkError}
      onCheck={props.onCheck}
      onSubmit={submit}
      onClose={props.onClose}
    >
      <NativeSelect
        label={t('reconcile.pay.fromAccount')}
        value={from}
        onChange={(e) => setFrom(e.currentTarget.value)}
        data={[
          { value: '', label: t('reconcile.pay.pickAccount') },
          ...sources.map((a) => ({ value: a.uid ?? '', label: a.name ?? '' })),
        ]}
      />
    </PaymentForm>
  )
}
