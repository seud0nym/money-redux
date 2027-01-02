import { Alert, Button, Group, Menu, Modal, Stack, Text } from '@mantine/core'
import { IconChevronDown } from '@tabler/icons-react'
import { useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText, readFailure } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount } from '../app/Amount'
import { BillName, billName } from '../bills/billName'
import { useAdvanceBill, useBills } from '../bills/useBills'
import type { Bill } from '../bills/useBills'
import { dateFormatter } from '../lib/date'
import type { MinorUnits } from '../lib/currency'
import type { RegisterContext } from './draft'
import { typeNames } from './entryTypes'
import type { EntryType } from './entryTypes'
import { takesTransfers } from './pickers'
import type { AccountSummary } from './pickers'
import { useTransferTargets } from './useEntry'

/** How many of the accounts last transferred to are listed first. */
const RECENT = 5

export interface CommonMenuProps {
  type: EntryType
  ctx: RegisterContext
  accounts: AccountSummary[]
  /** While the form saves. */
  disabled: boolean
  /** Fills in To. */
  onTransferTo: (accountUid: string) => void
}

/**
 * The entry form's button for what is entered often, following the form's type: this account's
 * scheduled bills of that direction, or for a transfer the accounts to transfer to. A bill chosen is
 * shown for review and then entered as the Bills page enters it, leaving the form as it is. As in
 * Money, a credit card has no such button.
 */
export function CommonMenu({ type, ctx, accounts, disabled, onTransferTo }: CommonMenuProps) {
  const { t } = useTranslation()
  const [opened, setOpened] = useState(false)
  // The bill being reviewed, as it was chosen.
  const [chosen, setChosen] = useState<Bill>()
  const button = useRef<HTMLButtonElement>(null)
  // Held here so that the review stays open until the answer is in: a refusal is shown in it.
  const enter = useAdvanceBill('enter')
  const transfer = type === 'transfer'
  const bills = useBills(undefined, !transfer && (opened || chosen !== undefined))
  const units = useMinorUnits().data
  const names = typeNames(ctx.kind)
  if (!names || ctx.kind === 'credit_card') return null

  function review(bill: Bill) {
    enter.reset()
    setChosen(bill)
  }

  function close() {
    setChosen(undefined)
    button.current?.focus()
  }

  return (
    <>
      <Menu
        opened={opened}
        onChange={setOpened}
        position="bottom-end"
        width={320}
        middlewares={{ flip: true, shift: true, size: true }}
      >
        <Menu.Target>
          <Button
            ref={button}
            variant="default"
            disabled={disabled}
            rightSection={<IconChevronDown size={14} aria-hidden />}
          >
            {t(`register.common.button.${names[type]}`)}
          </Button>
        </Menu.Target>
        <Menu.Dropdown
          mah="min(24rem, 60vh)"
          style={{ overflowY: 'auto', maxWidth: 'calc(100vw - 1rem)' }}
          // Esc here closes the menu only: the form would take it as Cancel.
          onKeyDown={(e) => {
            if (e.key === 'Escape') e.stopPropagation()
          }}
        >
          {transfer ? (
            <Targets ctx={ctx} accounts={accounts} onPick={onTransferTo} />
          ) : (
            <Bills
              query={bills}
              accountUid={ctx.accountUid}
              incoming={type === 'in'}
              units={units}
              locale={ctx.locale}
              onPick={review}
            />
          )}
        </Menu.Dropdown>
      </Menu>
      {/* Keys pressed in the dialog must not reach the form: Esc there would cancel the entry. */}
      <div style={{ display: 'contents' }} onKeyDown={(e) => e.stopPropagation()}>
        <Modal
          opened={chosen !== undefined}
          onClose={() => {
            if (!enter.isPending) close()
          }}
          returnFocus={false}
          title={t('register.common.reviewTitle')}
          closeButtonProps={{ 'aria-label': t('register.entry.close') }}
        >
          {chosen && units && (
            <Review
              key={`${chosen.scheduleUid}:${chosen.occurrenceOn}`}
              chosen={chosen}
              enter={enter}
              bills={bills.data}
              units={units}
              locale={ctx.locale}
              onClose={close}
            />
          )}
        </Modal>
      </div>
    </>
  )
}

/** This account's scheduled bills, of money out or of money in. */
function Bills({
  query,
  accountUid,
  incoming,
  units,
  locale,
  onPick,
}: {
  query: ReturnType<typeof useBills>
  accountUid: string
  incoming: boolean
  units: MinorUnits | undefined
  locale?: string
  onPick: (bill: Bill) => void
}) {
  const { t } = useTranslation()
  if (query.isError)
    return <Note text={readFailure(t, t('register.common.billsFailed'), query.error)} />
  if (!query.data || !units) return <Note text={t('register.common.loading')} />
  // Nothing owed counts as money out, as the Bills page takes it.
  const bills = query.data.filter(
    (b) => b.accountUid === accountUid && b.amountCents > 0 === incoming,
  )
  if (bills.length === 0) return <Note text={t('register.common.noBills')} />
  const format = dateFormatter(locale)
  return (
    <>
      <Menu.Label>{t('register.common.bills')}</Menu.Label>
      {bills.map((b) => (
        <Menu.Item
          key={`${b.scheduleUid}:${b.occurrenceOn}`}
          disabled={!b.linesMatch}
          onClick={() => onPick(b)}
        >
          <Group justify="space-between" wrap="nowrap" gap="xs">
            <Group gap="xs" wrap="nowrap">
              <Text size="sm">{b.dueOn && format(b.dueOn)}</Text>
              <Text size="sm" style={{ overflowWrap: 'anywhere' }}>
                {billName(t, b)}
              </Text>
            </Group>
            <Text size="sm" style={{ whiteSpace: 'nowrap' }}>
              <Amount
                cents={b.amountCents}
                currency={b.currency as string}
                units={units}
                locale={locale}
              />
            </Text>
          </Group>
          {!b.linesMatch && <Text size="xs">{t('bills.splitsMismatch')}</Text>}
        </Menu.Item>
      ))}
    </>
  )
}

/** The accounts to transfer to: those last transferred to first, then the rest. */
function Targets({
  ctx,
  accounts,
  onPick,
}: {
  ctx: RegisterContext
  accounts: AccountSummary[]
  onPick: (accountUid: string) => void
}) {
  const { t } = useTranslation()
  // The dropdown is mounted only while the menu is open.
  const targets = useTransferTargets(ctx.accountUid, true)
  if (targets.isPending) return <Note text={t('register.common.loading')} />
  const offered = accounts.filter((a) => takesTransfers(a) && a.uid !== ctx.accountUid)
  if (offered.length === 0) return <Note text={t('register.common.noAccounts')} />
  const recent = (targets.data ?? [])
    .flatMap((uid) => offered.filter((a) => a.uid === uid))
    .slice(0, RECENT)
  const others = offered.filter((a) => !recent.includes(a))
  const item = (a: AccountSummary) => (
    <Menu.Item key={a.uid} style={{ overflowWrap: 'anywhere' }} onClick={() => onPick(a.uid ?? '')}>
      {t('register.common.to', { account: a.name })}
    </Menu.Item>
  )
  return (
    <>
      {targets.isError && <Note text={t('register.common.accountsFailed')} />}
      {recent.map(item)}
      {others.length > 0 && (
        <>
          {recent.length > 0 && <Menu.Divider />}
          <Menu.Label>{t('register.common.otherAccounts')}</Menu.Label>
          {others.map(item)}
        </>
      )}
    </>
  )
}

/** A line in the menu that cannot be chosen. */
function Note({ text }: { text: string }) {
  return <Menu.Label>{text}</Menu.Label>
}

/** The occurrence chosen, as the Bills page shows it, with the button that enters it. */
function Review({
  chosen,
  enter,
  bills,
  units,
  locale,
  onClose,
}: {
  chosen: Bill
  enter: ReturnType<typeof useAdvanceBill>
  bills: Bill[] | undefined
  units: MinorUnits
  locale?: string
  onClose: () => void
}) {
  const { t } = useTranslation()
  // As last read, so that a bill changed elsewhere is shown, and entered, as it now is.
  const current = bills?.find(
    (b) => b.scheduleUid === chosen.scheduleUid && b.occurrenceOn === chosen.occurrenceOn,
  )
  const gone = bills !== undefined && !current && !enter.isPending && !enter.isSuccess
  const bill = current ?? chosen
  const rows: [string, ReactNode][] = [
    [t('bills.due'), bill.dueOn ? dateFormatter(locale)(bill.dueOn) : ''],
    [t('bills.payee'), <BillName key="name" bill={bill} />],
    [t('bills.account'), bill.accountName],
    [
      t('bills.amount'),
      <Amount
        key="amount"
        cents={bill.amountCents}
        currency={bill.currency as string}
        units={units}
        locale={locale}
      />,
    ],
  ]
  return (
    <Stack>
      <dl style={{ display: 'grid', gridTemplateColumns: 'auto 1fr', gap: '0.25rem 1rem' }}>
        {rows.map(([label, value]) => (
          <div key={label} style={{ display: 'contents' }}>
            <Text component="dt" size="sm" c="dimmed">
              {label}
            </Text>
            <Text component="dd" size="sm" m={0}>
              {value}
            </Text>
          </div>
        ))}
      </dl>
      {enter.error && (
        <Alert color="red" role="alert">
          {errorText(t, enter.error)}
        </Alert>
      )}
      {gone && <Alert color="yellow">{t('register.common.gone')}</Alert>}
      <Group justify="end">
        <Button variant="default" disabled={enter.isPending} onClick={onClose}>
          {t('register.entry.cancel')}
        </Button>
        <Button
          data-autofocus
          loading={enter.isPending}
          disabled={gone || !bill.linesMatch}
          onClick={() => enter.mutate(bill, { onSuccess: onClose })}
        >
          {t('register.common.enter')}
        </Button>
      </Group>
    </Stack>
  )
}
