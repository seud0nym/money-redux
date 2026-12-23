import { Alert, Button, Group, Loader, Modal, Stack, Text, TextInput } from '@mantine/core'
import { useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { formatAmountInput, parseAmount } from '../lib/amount'
import type { MinorUnits } from '../lib/currency'
import { dateFormatter } from '../lib/date'
import { BillName } from './billName'
import type { Bill } from './useBills'
import { isStaleSchedule, useChangeOccurrence, useSchedule } from './useSchedule'
import type { ScheduleDetail } from './useSchedule'

/**
 * Changes one coming occurrence's date or amount without changing the series. The schedule is read
 * for its version and any change already made to the occurrence.
 */
export function OccurrenceModal({
  bill,
  units,
  locale,
  onClose,
}: {
  bill: Bill | undefined
  units: MinorUnits
  locale?: string
  onClose: () => void
}) {
  const { t } = useTranslation()
  return (
    <Modal opened={bill !== undefined} onClose={onClose} title={t('bills.occurrence.title')}>
      {bill && (
        <OccurrenceSession
          key={`${bill.scheduleUid}:${bill.occurrenceOn}`}
          bill={bill}
          units={units}
          locale={locale}
          onClose={onClose}
        />
      )}
    </Modal>
  )
}

interface SessionProps {
  bill: Bill
  units: MinorUnits
  locale?: string
  onClose: () => void
}

function OccurrenceSession(props: SessionProps) {
  const { t } = useTranslation()
  const schedule = useSchedule(props.bill.scheduleUid ?? '')
  const client = useQueryClient()
  const [snapshot, setSnapshot] = useState<ScheduleDetail>()
  const [reloads, setReloads] = useState(0)
  const [reloading, setReloading] = useState(false)
  if (schedule.data && !schedule.isError && !snapshot && !reloading) setSnapshot(schedule.data)

  async function reload() {
    setReloading(true)
    setSnapshot(undefined)
    // The occurrence may have been moved too: the list, which gives its date and amount, first.
    await client.invalidateQueries({ queryKey: ['bills'] })
    await schedule.refetch()
    setReloading(false)
    setReloads((n) => n + 1)
  }

  if (snapshot) {
    return (
      <OccurrenceForm key={reloads} {...props} schedule={snapshot} onReload={() => void reload()} />
    )
  }
  if (schedule.isError) return <Alert color="red">{errorText(t, schedule.error)}</Alert>
  return <Loader aria-label={t('bills.loading')} />
}

function OccurrenceForm({
  bill,
  units,
  locale,
  onClose,
  schedule,
  onReload,
}: SessionProps & { schedule: ScheduleDetail; onReload: () => void }) {
  const { t } = useTranslation()
  const write = useChangeOccurrence()
  const [error, setError] = useState<unknown>()
  const occurrenceOn = bill.occurrenceOn ?? ''
  const existing = (schedule.exceptions ?? []).find((e) => e.occurrenceOn === occurrenceOn)
  const currency = bill.currency ?? schedule.currency
  const digits = currency ? units(currency) : null
  // Typed as a positive number in the schedule's direction, as in the editor.
  const sign = schedule.amountCents > 0 ? 1 : -1
  // Read once: a later read of the list must not change what counts as typed.
  const [initialAmount] = useState(() =>
    digits === null ? '' : formatAmountInput(bill.amountCents * sign || 0, digits, locale),
  )
  const [dueOn, setDueOn] = useState(bill.dueOn ?? occurrenceOn)
  const [amount, setAmount] = useState(initialAmount)

  function send(change: { movedToOn: string | null; amountCents: number | null } | null) {
    setError(undefined)
    write.mutate(
      { uid: schedule.uid ?? '', version: schedule.version, occurrenceOn, change },
      { onSuccess: onClose, onError: setError },
    )
  }

  function submit(e: FormEvent) {
    e.preventDefault()
    if (write.isPending) return
    if (!dueOn) {
      setError(new ApiError('DATE_REQUIRED'))
      return
    }
    // An amount left as shown keeps what it was: a worked-out amount stays worked out.
    let amountCents = existing?.amountCents ?? null
    if (digits !== null && amount !== initialAmount) {
      const typed = parseAmount(amount, digits, locale)
      if (typed === null) {
        setError(new ApiError('AMOUNT_INVALID', { field: 'amountCents' }))
        return
      }
      amountCents = typed * sign || 0
    }
    const movedToOn = dueOn === occurrenceOn ? null : dueOn
    if (movedToOn !== null || amountCents !== null) send({ movedToOn, amountCents })
    else if (existing) send(null)
    else onClose()
  }

  return (
    <form onSubmit={submit}>
      <Stack>
        <Text fw={500}>
          <BillName bill={bill} />
        </Text>
        <Text size="sm">
          {t('bills.occurrence.intro', { date: dateFormatter(locale)(occurrenceOn) })}
        </Text>
        <TextInput
          type="date"
          label={t('bills.occurrence.dueOn')}
          value={dueOn}
          onChange={(e) => setDueOn(e.currentTarget.value)}
        />
        {digits !== null && (
          <TextInput
            label={t('bills.amount')}
            value={amount}
            inputMode="decimal"
            onChange={(e) => setAmount(e.currentTarget.value)}
          />
        )}
        {error !== undefined && (
          <Alert color="red" role="alert">
            <Group justify="space-between">
              <Text size="sm">
                {isStaleSchedule(error) ? t('bills.stale') : errorText(t, error)}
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
          <div>
            {existing && (
              <Button variant="default" disabled={write.isPending} onClick={() => send(null)}>
                {t('bills.occurrence.undo')}
              </Button>
            )}
          </div>
          <Group gap="xs">
            <Button variant="default" onClick={onClose}>
              {t('register.entry.cancel')}
            </Button>
            <Button type="submit" loading={write.isPending}>
              {t('register.entry.save')}
            </Button>
          </Group>
        </Group>
      </Stack>
    </form>
  )
}
