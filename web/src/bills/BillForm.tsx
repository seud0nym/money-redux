import {
  Alert,
  Button,
  Checkbox,
  Group,
  List,
  Loader,
  Modal,
  NativeSelect,
  Paper,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ReadFailed } from '../app/ReadFailed'
import { useLocation, useNavigate, useParams, useSearchParams } from 'react-router-dom'
import { useUnsavedDraft } from '../app/unsaved'
import { useAccounts } from '../accounts/useAccounts'
import { errorText } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import type { MinorUnits } from '../lib/currency'
import { dateFormatter, today } from '../lib/date'
import { dropTransfer, emptyLine, followCurrency, kindOfAmount, NO_TARGET } from '../register/draft'
import type { EntryContext, KindBySign, LineDraft, Target } from '../register/draft'
import { PayeePicker, TargetPicker } from '../register/pickers'
import type { AccountSummary } from '../register/pickers'
import { SplitEditor } from '../register/SplitEditor'
import { isUidInUse, useTxn } from '../register/useEntry'
import type { PayeeItem, TxnDetail } from '../register/useEntry'
import { useFormatLocale } from '../settings/FormatSettings'
import { scheduleFromTxn } from './fromTxn'
import { FROM_PARAM } from './place'
import {
  BILL_TYPES,
  CHOSEN_METHODS,
  draftFromSchedule,
  FREQUENCIES,
  LAST_DAY,
  newSchedule,
  ruleChanged,
  ruleDays,
  toInput,
  usesMonthDay,
  wholeNumber,
} from './scheduleDraft'
import type { BillType, Frequency, ScheduleDraft } from './scheduleDraft'
import { ruleSummary } from './summary'
import {
  isStaleSchedule,
  useDeleteSchedule,
  useEndSchedule,
  useSaveSchedule,
  useSchedule,
  useScheduleDates,
} from './useSchedule'
import type { ScheduleDetail } from './useSchedule'

/** How many coming dates the preview lists. */
const PREVIEW = 5

/**
 * The bill screen: `/bills/new` creates a schedule, `/bills/:uid/edit` edits, ends or deletes one.
 * Saving or cancelling goes to the list of bills, or to the `back` of the navigation that came here.
 */
export function BillScreen() {
  const { uid } = useParams()
  const from = useSearchParams()[0].get(FROM_PARAM)
  if (!uid && from) return <FromTxn key={from} txnUid={from} />
  return <BillSession key={uid ?? 'new'} uid={uid} />
}

/** A new bill filled in from a transaction, which is read first. */
function FromTxn({ txnUid }: { txnUid: string }) {
  const { t } = useTranslation()
  const txn = useTxn(txnUid)
  // A read kept from the editor that has just saved it is out of date, so the first fresh one is
  // waited for. It is held: a later read that fails must not take away a form being typed in.
  const [first, setFirst] = useState<TxnDetail>()
  if (!first && txn.isFetchedAfterMount && txn.isSuccess) setFirst(txn.data)
  if (first) return <BillSession from={first} />
  if (txn.isError) return <Alert color="red">{errorText(t, txn.error)}</Alert>
  return <Loader aria-label={t('bills.loading')} />
}

function BillSession({ uid, from }: { uid?: string; from?: TxnDetail }) {
  const { t } = useTranslation()
  const schedule = useSchedule(uid)
  const accounts = useAccounts()
  const units = useMinorUnits()
  // The schedule as the edit session read it: a later read must not replace what is being typed.
  const [snapshot, setSnapshot] = useState<ScheduleDetail>()
  const [reloads, setReloads] = useState(0)
  const [reloading, setReloading] = useState(false)
  if (uid && schedule.data && !schedule.isError && !snapshot && !reloading) {
    setSnapshot(schedule.data)
  }

  async function reload() {
    setReloading(true)
    setSnapshot(undefined)
    await schedule.refetch()
    setReloading(false)
    setReloads((n) => n + 1)
  }

  // A later read that fails is said above the form, which keeps what was typed and is not saved
  // until the read succeeds.
  const unread = schedule.isError || accounts.isError || units.isError
  const failure = unread && (
    <ReadFailed
      message={schedule.isError ? errorText(t, schedule.error) : t('bills.failed')}
      onRetry={() => {
        void accounts.refetch()
        void units.refetch()
        if (uid) void schedule.refetch()
      }}
    />
  )
  if (!accounts.data || !units.data || (uid && !snapshot)) {
    return failure || <Loader aria-label={t('bills.loading')} />
  }
  return (
    <>
      {failure}
      <BillForm
        key={reloads}
        schedule={snapshot}
        from={from}
        accounts={accounts.data.accounts ?? []}
        units={units.data}
        unread={unread}
        onReload={() => void reload()}
      />
    </>
  )
}

function BillForm({
  schedule,
  from,
  accounts,
  units,
  unread,
  onReload,
}: {
  schedule?: ScheduleDetail
  /** The transaction that a new bill is filled in from. */
  from?: TxnDetail
  accounts: AccountSummary[]
  units: MinorUnits
  /** What the form reads could not be read again, so it is not saved meanwhile. */
  unread: boolean
  onReload: () => void
}) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const navigate = useNavigate()
  const back = (useLocation().state as { back?: string } | null)?.back
  // Not to be come back to with the browser's Back: saving again would make a second bill.
  const leave = () => void navigate(back ?? '/bills', { replace: back !== undefined })

  function contextFor(accountUid: string): EntryContext {
    const account = accounts.find((a) => a.uid === accountUid)
    return {
      accountUid,
      currency: account?.currency ?? schedule?.currency ?? accounts[0]?.currency ?? '',
      locale,
      minorUnits: units,
      // Schedules post no other-currency amount, so no line asks for one.
      currencyOf: () => undefined,
      canTransfer: (other, currency) =>
        other !== accountUid && accounts.find((a) => a.uid === other)?.currency === currency,
      transferLabel: (other) =>
        t('register.entry.transferOption', {
          account: accounts.find((a) => a.uid === other)?.name ?? '',
        }),
      pathSeparator: t('register.pathSeparator'),
    }
  }

  const [stored] = useState<ScheduleDraft | undefined>(() =>
    schedule ? draftFromSchedule(schedule, contextFor(schedule.accountUid ?? '')) : undefined,
  )
  const [draft, setDraft] = useState<ScheduleDraft>(
    () => stored ?? (from ? scheduleFromTxn(from, accounts, contextFor) : newSchedule(today())),
  )
  useUnsavedDraft(draft)
  // A reminder stored with no account may stay without one.
  const withoutAccount = stored !== undefined && !stored.accountUid
  const [error, setError] = useState<unknown>()
  const [splitOpen, setSplitOpen] = useState(false)
  const [ending, setEnding] = useState(false)
  const [deleting, setDeleting] = useState(false)
  const save = useSaveSchedule()
  const end = useEndSchedule()
  const remove = useDeleteSchedule()
  // While a write is on its way nothing typed or picked is taken: going to the list when it succeeds
  // would lose it. Text fields are also read only, not disabled, so that the field in use keeps the
  // focus; a select or a checkbox has no read only, so its change is just dropped.
  const busy = save.isPending || end.isPending || remove.isPending
  const update = (change: (d: ScheduleDraft) => ScheduleDraft) => {
    if (!busy) setDraft(change)
  }

  const live = contextFor(draft.accountUid)
  // As in the register: an amount typed keeps the currency it was typed in, so that the server can
  // refuse it once the account is in another.
  const current = draft.accountUid ? followCurrency(draft, live) : draft
  if (current !== draft) setDraft(current)
  const ctx = draft.currency ? { ...live, currency: draft.currency } : live
  const usable = (a: AccountSummary) => a.kind !== 'investment' && !a.closed
  const fromAccounts = accounts.filter((a) => usable(a) || a.uid === draft.accountUid)
  const line = draft.lines[0]
  const transferTo = line.target.kind === 'transfer' ? line.target.accountUid : ''
  // A transfer posts no other-currency amount, so only accounts in this currency are offered.
  const toAccounts = accounts.filter(
    (a) => ctx.canTransfer?.(a.uid ?? '', ctx.currency) && (usable(a) || a.uid === transferTo),
  )
  const split = draft.type !== 'transfer' && draft.lines.length > 1
  const frequency = draft.frequency
  const ended = schedule !== undefined && !schedule.active
  // A bill's amounts are typed positive in the direction of its type.
  const typeKind = draft.type === 'deposit' ? 'income' : 'expense'
  const kinds: KindBySign = { positive: typeKind, blank: typeKind }

  const set = (patch: Partial<ScheduleDraft>) => update((d) => ({ ...d, ...patch }))
  const setLine = (change: (l: LineDraft) => LineDraft) =>
    update((d) => ({ ...d, lines: [change(d.lines[0]), ...d.lines.slice(1)] }))

  function setType(type: BillType) {
    // A transfer is one line to an account; leaving it, that line starts over.
    update((d) => {
      if (type === 'transfer') {
        const first = d.lines[0]
        const keep = d.lines.length === 1 && first.target.kind === 'transfer'
        return { ...d, type, lines: keep ? d.lines : [emptyLine()] }
      }
      return { ...d, type, lines: d.type === 'transfer' ? [emptyLine()] : d.lines }
    })
  }

  function setAccount(accountUid: string) {
    const next = contextFor(accountUid)
    update((d) => {
      // With no account chosen, the amounts keep the currency they were typed in, unless the
      // schedule can be saved that way: then they are in the base currency.
      if (!accountUid && !withoutAccount) return { ...d, accountUid }
      // Amounts typed in another currency are not amounts in this account's.
      const restart = d.currency !== '' && d.currency !== next.currency
      return {
        ...d,
        accountUid,
        currency: next.currency,
        amount: restart ? '' : d.amount,
        lines: d.lines.map((line) => {
          const l = dropTransfer(line, next)
          return restart ? { ...l, amount: '' } : l
        }),
      }
    })
  }

  // ---- preview ----------------------------------------------------------------------------------

  const interval = frequency === 'once' ? 1 : wholeNumber(draft.intervalCount)
  const days = ruleDays(draft)
  const unchanged = stored !== undefined && !ruleChanged(draft, stored)
  // What saving would take as the next date: the one typed, the stored one while the rule is
  // unchanged, else the changed rule's first date from it.
  const typedNext =
    stored && draft.nextDueOn !== stored.nextDueOn ? draft.nextDueOn || undefined : undefined
  const nextDueOn = typedNext ?? (unchanged ? stored.nextDueOn || undefined : undefined)
  const preview = useScheduleDates(
    interval !== null && draft.startOn && !ended
      ? {
          frequency,
          intervalCount: interval,
          ...days,
          startOn: draft.startOn,
          nextDueOn,
          from: nextDueOn ? undefined : stored?.nextDueOn || undefined,
          count: PREVIEW,
        }
      : null,
  )
  const maxOccurrences = wholeNumber(draft.maxOccurrences) ?? undefined
  const left =
    maxOccurrences === undefined
      ? PREVIEW
      : Math.max(0, maxOccurrences - (schedule?.occurrencesDone ?? 0))
  const dates = (preview.data ?? []).filter((d) => !draft.endOn || d <= draft.endOn).slice(0, left)
  const formatDate = dateFormatter(locale)

  // ---- writes -----------------------------------------------------------------------------------

  async function submit(e: FormEvent) {
    e.preventDefault()
    if (busy) return
    setError(undefined)
    try {
      await save.mutateAsync({
        uid: draft.uid,
        version: draft.version,
        input: toInput(draft, ctx, stored),
      })
      leave()
    } catch (err) {
      setError(err)
    }
  }

  function confirmEnd() {
    if (!draft.uid || draft.version === undefined) return
    setError(undefined)
    end.mutate(
      { uid: draft.uid, version: draft.version },
      {
        onSuccess: () => void navigate('/bills'),
        onError: (err) => {
          setEnding(false)
          setError(err)
        },
      },
    )
  }

  function confirmDelete() {
    if (!draft.uid || draft.version === undefined) return
    setError(undefined)
    remove.mutate(
      { uid: draft.uid, version: draft.version },
      {
        onSuccess: () => void navigate('/bills'),
        onError: (err) => {
          setDeleting(false)
          setError(err)
        },
      },
    )
  }

  const dayOptions = [
    { value: '', label: t('bills.form.startDay') },
    ...Array.from({ length: 31 }, (_, i) => ({ value: String(i + 1), label: String(i + 1) })),
    { value: String(LAST_DAY), label: t('bills.form.lastDay') },
  ]
  const methods = [...CHOSEN_METHODS, ...(stored ? [stored.amountMethod] : [])].filter(
    (m, i, all) => all.indexOf(m) === i,
  )
  const accountOption = (a: AccountSummary) => ({ value: a.uid ?? '', label: a.name ?? '' })
  const title = stored ? t('bills.form.editTitle') : t('bills.form.newTitle')

  return (
    <Stack maw={640}>
      <Title order={1}>{title}</Title>
      {ended && <Alert color="yellow">{t('bills.form.ended')}</Alert>}
      <Paper withBorder p="md">
        <form aria-label={title} onSubmit={(e) => void submit(e)}>
          <Stack>
            <NativeSelect
              label={t('bills.form.type')}
              value={draft.type}
              data={BILL_TYPES.map((v) => ({ value: v, label: t(`bills.form.types.${v}`) }))}
              onChange={(e) => setType(e.currentTarget.value as BillType)}
            />
            <NativeSelect
              label={t(draft.type === 'deposit' ? 'bills.form.intoAccount' : 'bills.form.account')}
              value={draft.accountUid}
              data={[
                {
                  value: '',
                  label: withoutAccount ? t('bills.noAccount') : t('bills.form.chooseAccount'),
                },
                ...fromAccounts.map(accountOption),
              ]}
              onChange={(e) => setAccount(e.currentTarget.value)}
            />
            {draft.type === 'transfer' && (
              <NativeSelect
                label={t('bills.form.toAccount')}
                value={transferTo}
                data={[
                  { value: '', label: t('bills.form.chooseAccount') },
                  ...toAccounts.map(accountOption),
                ]}
                onChange={(e) => {
                  const to = e.currentTarget.value
                  const target: Target = to
                    ? { kind: 'transfer', accountUid: to, label: ctx.transferLabel(to) }
                    : NO_TARGET
                  setLine((l) => ({
                    ...l,
                    target,
                    targetText: target.kind === 'none' ? '' : target.label,
                  }))
                }}
              />
            )}
            <PayeePicker
              readOnly={busy}
              label={t('bills.payee')}
              text={draft.payeeText}
              pickedName={draft.payeeUid ? draft.payeeName : undefined}
              onText={(payeeText) => set({ payeeText })}
              onPick={(p: PayeeItem) =>
                set({ payeeUid: p.uid, payeeName: p.name ?? '', payeeText: p.name ?? '' })
              }
            />
            <Group grow align="end">
              <TextInput
                readOnly={busy}
                label={t('bills.amount')}
                value={draft.amount}
                inputMode="decimal"
                onChange={(e) => set({ amount: e.currentTarget.value })}
              />
              <NativeSelect
                label={t('bills.form.amountMethod')}
                value={draft.amountMethod}
                data={methods.map((m) => ({ value: m, label: t(`bills.form.methods.${m}`) }))}
                onChange={(e) => set({ amountMethod: e.currentTarget.value })}
              />
              {draft.amountMethod === 'average' && (
                <TextInput
                  readOnly={busy}
                  label={t('bills.form.estimateCount')}
                  value={draft.estimateCount}
                  inputMode="numeric"
                  onChange={(e) => set({ estimateCount: e.currentTarget.value })}
                />
              )}
            </Group>
            {draft.type !== 'transfer' && (
              <Group align="end" wrap="nowrap">
                {split ? (
                  <TextInput
                    flex={1}
                    label={t('register.entry.category')}
                    value={t('register.entry.splitSummary', { count: draft.lines.length })}
                    readOnly
                    onClick={() => {
                      if (!busy) setSplitOpen(true)
                    }}
                  />
                ) : (
                  <TargetPicker
                    readOnly={busy}
                    flex={1}
                    label={t('register.entry.category')}
                    text={line.targetText}
                    target={line.target}
                    ctx={ctx}
                    accounts={accounts}
                    newKind={kindOfAmount(draft.amount, ctx, kinds)}
                    onText={(text) =>
                      setLine((l) => ({
                        ...l,
                        targetText: text,
                        target:
                          l.target.kind !== 'none' && text === l.target.label
                            ? l.target
                            : NO_TARGET,
                      }))
                    }
                    onPick={(target: Target) =>
                      setLine((l) => ({
                        ...l,
                        target,
                        targetText: target.kind === 'none' ? '' : target.label,
                      }))
                    }
                  />
                )}
                <Button variant="default" disabled={busy} onClick={() => setSplitOpen(true)}>
                  {t('register.entry.split')}
                </Button>
              </Group>
            )}
            <Group grow>
              <TextInput
                readOnly={busy}
                label={t('register.entry.number')}
                value={draft.number}
                onChange={(e) => set({ number: e.currentTarget.value })}
              />
              <TextInput
                readOnly={busy}
                label={t('register.entry.memo')}
                value={draft.memo}
                onChange={(e) => set({ memo: e.currentTarget.value })}
              />
            </Group>

            <Title order={2} size="h5">
              {t('bills.form.schedule')}
            </Title>
            <SimpleGrid cols={2}>
              <NativeSelect
                label={t('bills.form.frequency')}
                value={frequency}
                data={FREQUENCIES.map((v) => ({
                  value: v,
                  label: t(`bills.form.frequencies.${v}`),
                }))}
                onChange={(e) => set({ frequency: e.currentTarget.value as Frequency })}
              />
              {frequency !== 'once' && (
                <TextInput
                  readOnly={busy}
                  label={t('bills.form.every')}
                  value={draft.intervalCount}
                  inputMode="numeric"
                  onChange={(e) => set({ intervalCount: e.currentTarget.value })}
                />
              )}
              {usesMonthDay(frequency) && (
                <NativeSelect
                  label={t('bills.form.monthDay')}
                  value={draft.monthDay}
                  data={dayOptions}
                  onChange={(e) => set({ monthDay: e.currentTarget.value })}
                />
              )}
              {frequency === 'semi_monthly' && (
                <NativeSelect
                  label={t('bills.form.monthDay2')}
                  value={draft.monthDay2}
                  data={dayOptions}
                  onChange={(e) => set({ monthDay2: e.currentTarget.value })}
                />
              )}
            </SimpleGrid>
            <Group grow>
              <TextInput
                readOnly={busy}
                type="date"
                label={t('bills.form.startOn')}
                value={draft.startOn}
                onChange={(e) => set({ startOn: e.currentTarget.value })}
              />
              {stored && !ended && (
                <TextInput
                  readOnly={busy}
                  type="date"
                  label={t('bills.form.nextDueOn')}
                  value={draft.nextDueOn}
                  onChange={(e) => set({ nextDueOn: e.currentTarget.value })}
                />
              )}
            </Group>
            {frequency !== 'once' && (
              <Group grow>
                <TextInput
                  readOnly={busy}
                  type="date"
                  label={t('bills.form.endOn')}
                  value={draft.endOn}
                  onChange={(e) => set({ endOn: e.currentTarget.value })}
                />
                <TextInput
                  readOnly={busy}
                  label={t('bills.form.maxOccurrences')}
                  value={draft.maxOccurrences}
                  inputMode="numeric"
                  onChange={(e) => set({ maxOccurrences: e.currentTarget.value })}
                />
              </Group>
            )}
            <Checkbox
              label={t('bills.form.autoEnter')}
              checked={draft.autoEnter}
              onChange={(e) => set({ autoEnter: e.currentTarget.checked })}
            />
            {draft.autoEnter && (
              <TextInput
                readOnly={busy}
                label={t('bills.form.autoEnterDays')}
                description={t('bills.form.autoEnterDaysHint')}
                value={draft.autoEnterDays}
                inputMode="numeric"
                onChange={(e) => set({ autoEnterDays: e.currentTarget.value })}
              />
            )}
            {preview.isError && (
              <Alert color="red" role="alert">
                {errorText(t, preview.error)}
              </Alert>
            )}
            {interval !== null && draft.startOn && (
              <Stack gap={4} data-testid="preview">
                <Text fw={500}>
                  {ruleSummary(
                    t,
                    {
                      frequency,
                      intervalCount: interval,
                      ...days,
                      startOn: draft.startOn,
                      firstOn: preview.data?.[0],
                      endOn: draft.endOn || undefined,
                      maxOccurrences,
                    },
                    locale,
                  )}
                </Text>
                {dates.length > 0 && (
                  <>
                    <Text size="sm" c="dimmed">
                      {t('bills.form.nextDates')}
                    </Text>
                    <List size="sm">
                      {dates.map((d) => (
                        <List.Item key={d}>{formatDate(d)}</List.Item>
                      ))}
                    </List>
                  </>
                )}
              </Stack>
            )}

            {error !== undefined && (
              <Alert color="red" role="alert">
                <Group justify="space-between">
                  <Text size="sm">
                    {isStaleSchedule(error)
                      ? t('bills.stale')
                      : isUidInUse(error)
                        ? t('bills.uidInUse')
                        : errorText(t, error)}
                  </Text>
                  {isStaleSchedule(error) && (
                    <Button size="xs" variant="default" onClick={onReload}>
                      {t('register.entry.reload')}
                    </Button>
                  )}
                </Group>
              </Alert>
            )}
            <Group justify="space-between">
              <Group gap="xs">
                {stored && !ended && (
                  <Button
                    variant="default"
                    color="red"
                    disabled={busy}
                    onClick={() => setEnding(true)}
                  >
                    {t('bills.form.end')}
                  </Button>
                )}
                {schedule && !schedule.hasEntries && (
                  <Button
                    variant="default"
                    color="red"
                    disabled={busy}
                    onClick={() => setDeleting(true)}
                  >
                    {t('bills.form.delete')}
                  </Button>
                )}
              </Group>
              <Group gap="xs">
                <Button variant="default" onClick={leave}>
                  {t('register.entry.cancel')}
                </Button>
                {!ended && (
                  <Button type="submit" loading={busy} disabled={unread}>
                    {t('register.entry.save')}
                  </Button>
                )}
              </Group>
            </Group>
          </Stack>
        </form>
      </Paper>
      {/* Outside the form, so that the editor's Enter does not submit the form. */}
      <SplitEditor
        opened={splitOpen}
        amount={draft.amount}
        lines={draft.lines}
        currency={ctx.currency}
        ctx={draft.accountUid ? live : ctx}
        accounts={accounts}
        kinds={kinds}
        onClose={() => setSplitOpen(false)}
        onDone={({ amount, currency, lines }) => {
          // The currency is empty until there is an account.
          if (draft.accountUid) set({ currency })
          set({ amount, lines: lines.length === 1 ? [{ ...lines[0], amount }] : lines })
          setSplitOpen(false)
        }}
      />
      <Modal opened={ending} onClose={() => setEnding(false)} title={t('bills.form.endTitle')}>
        <Stack>
          <Text size="sm">{t('bills.form.endConfirm')}</Text>
          <Group justify="end">
            <Button variant="default" onClick={() => setEnding(false)}>
              {t('register.entry.cancel')}
            </Button>
            <Button color="red" loading={end.isPending} onClick={confirmEnd}>
              {t('bills.form.end')}
            </Button>
          </Group>
        </Stack>
      </Modal>
      <Modal
        opened={deleting}
        onClose={() => setDeleting(false)}
        title={t('bills.form.deleteTitle')}
      >
        <Stack>
          <Text size="sm">{t('bills.form.deleteConfirm')}</Text>
          <Group justify="end">
            <Button variant="default" onClick={() => setDeleting(false)}>
              {t('register.entry.cancel')}
            </Button>
            <Button color="red" loading={remove.isPending} onClick={confirmDelete}>
              {t('bills.form.delete')}
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Stack>
  )
}
