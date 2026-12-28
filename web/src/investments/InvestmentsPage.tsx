import {
  Alert,
  Anchor,
  Badge,
  Button,
  Flex,
  Group,
  Loader,
  Modal,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  Title,
  Tooltip,
} from '@mantine/core'
import { IconCoin } from '@tabler/icons-react'
import { useRef, useState, type ReactElement, type ReactNode } from 'react'
import { Trans, useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { useUnsaved } from '../app/unsaved'
import { errorText } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { parseAmount } from '../lib/amount'
import { Amount, UNKNOWN_AMOUNT as UNKNOWN } from '../app/Amount'
import { CollapseAllButton, CollapseButton } from '../app/CollapseButton'
import { TOOLTIP_EVENTS } from '../app/iconButton'
import classes from '../app/listTable.module.css'
import { RowAction } from '../app/RowAction'
import { useCollapsed } from '../app/useCollapsed'
import type { MinorUnits } from '../lib/currency'
import { formatDate, today } from '../lib/date'
import { newUid } from '../lib/uid'
import { useFormatLocale } from '../settings/FormatSettings'
import { formatScaled } from '../lib/scaled'
import { SecuritiesSection } from './SecuritiesSection'
import {
  useCreateValuation,
  useInvestments,
  usePutPrice,
  type Holding,
  type InvestmentAccount,
} from './useInvestments'

/** The columns of the table of accounts. */
const COLUMNS = 8

/** A cents figure, or a dash when the server could not work it out. */
function money(
  cents: number | null | undefined,
  currency: string,
  units: MinorUnits,
  locale?: string,
): ReactElement {
  return <Amount cents={cents ?? null} currency={currency} units={units} locale={locale} />
}

/** Per-currency totals as exact integers; a currency's figure is unknown if any item's is. */
function totalsBy<T extends { currency: string }>(
  items: T[],
  pick: (item: T) => number | null | undefined,
): [string, bigint | null][] {
  const sums = new Map<string, bigint | null>()
  for (const a of items) {
    const v = pick(a)
    const prev = sums.get(a.currency)
    if (prev === null || v == null) sums.set(a.currency, null)
    else sums.set(a.currency, (prev ?? 0n) + BigInt(v))
  }
  return [...sums.entries()]
}

function PriceForm({ holding, onClose }: { holding: Holding; onClose: () => void }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const put = usePutPrice()
  // The currency the price is typed in: a refetch while the form is open must not change it.
  const [currency] = useState(holding.currency)
  const [asOf, setAsOf] = useState(today())
  const [price, setPrice] = useState('')
  const [invalid, setInvalid] = useState(false)

  const submit = () => {
    const priceE10 = parseAmount(price, 10, locale)
    if (priceE10 === null || !asOf) {
      setInvalid(true)
      return
    }
    setInvalid(false)
    put.mutate(
      { securityUid: holding.securityUid, asOf, priceE10, currencyCode: currency },
      { onSuccess: onClose },
    )
  }

  return (
    <Modal
      opened
      onClose={onClose}
      title={t('investments.priceFor', { name: holding.securityName })}
    >
      <Stack>
        <TextInput
          type="date"
          label={t('investments.priceDate')}
          value={asOf}
          onChange={(e) => setAsOf(e.currentTarget.value)}
        />
        <TextInput
          label={t('investments.priceIn', { currency })}
          value={price}
          onChange={(e) => setPrice(e.currentTarget.value)}
          error={invalid ? t('investments.priceInvalid') : undefined}
        />
        {put.isError && (
          <Alert color="red" role="alert">
            {errorText(t, put.error)}
          </Alert>
        )}
        <Button onClick={submit} loading={put.isPending}>
          {t('investments.savePrice')}
        </Button>
      </Stack>
    </Modal>
  )
}

function HoldingRow({
  holding: h,
  account,
  units,
  locale,
}: {
  holding: Holding
  account: InvestmentAccount
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  return (
    <Table.Tr>
      <Table.Td>
        <div className={classes.name}>
          {h.securityName}
          {h.costMethod === 'AVERAGE' && (
            <Tooltip
              label={t('investments.averageCostExplanation')}
              multiline
              w={260}
              events={TOOLTIP_EVENTS}
            >
              <Badge
                ml="xs"
                size="xs"
                variant="light"
                tabIndex={0}
                aria-label={t('investments.averageCostExplanation')}
              >
                {t('investments.averageCost')}
              </Badge>
            </Tooltip>
          )}
          {h.symbol && (
            <Text span c="dimmed" ml="xs" className={classes.amount}>
              {h.symbol}
            </Text>
          )}
        </div>
      </Table.Td>
      <Table.Td ta="right" className={classes.amount}>
        {formatScaled(h.quantityE8, 8, locale)}
      </Table.Td>
      <Table.Td ta="right" className={classes.wide}>
        <span className={classes.amount}>
          {h.priceE10 == null ? UNKNOWN : formatScaled(h.priceE10, 10, locale, 2, 10)}
        </span>
        {h.priceOn && (
          <>
            {' '}
            <Text span c="dimmed" size="xs" ml={4} className={classes.amount}>
              {formatDate(h.priceOn, locale)}
            </Text>
          </>
        )}
      </Table.Td>
      <Table.Td ta="right" className={classes.amount}>
        {money(h.marketValueCents, h.currency, units, locale)}
      </Table.Td>
      <Table.Td ta="right" className={classes.amount}>
        {money(h.costBasisCents, account.currency, units, locale)}
      </Table.Td>
      <Table.Td ta="right" className={classes.amount}>
        {money(h.unrealisedGainCents, account.currency, units, locale)}
      </Table.Td>
      <Table.Td ta="right" className={classes.amount}>
        {money(h.realisedGainCents, account.currency, units, locale)}
      </Table.Td>
      <Table.Td>
        <RowAction
          icon={IconCoin}
          label={t('investments.enterPriceNamed', { name: h.securityName })}
          title={t('investments.enterPrice')}
          onClick={() => setOpen(true)}
        />
        {open && <PriceForm holding={h} onClose={() => setOpen(false)} />}
      </Table.Td>
    </Table.Tr>
  )
}

/** A line of cash, or of the account's value, with its amount under the holdings' market values. */
function AmountRow({
  label,
  amount,
  testId,
  total = false,
}: {
  label: ReactNode
  amount: ReactNode
  testId: string
  total?: boolean
}) {
  const Cell = total ? Table.Th : Table.Td
  return (
    <Table.Tr data-testid={testId}>
      <Cell colSpan={3}>
        <div className={classes.name}>{label}</div>
      </Cell>
      <Cell ta="right" className={classes.amount}>
        {amount}
      </Cell>
      <Cell colSpan={4} />
    </Table.Tr>
  )
}

/**
 * The account's cash and, after it, its value: the holdings' total above plus these lines. It sits
 * below that total so that the figures add up downwards.
 */
function CashRows({
  account: a,
  units,
  locale,
}: {
  account: InvestmentAccount
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  if (a.linkedCash.length === 0 && a.cashCents === 0) return null
  return (
    <>
      {a.linkedCash.map((l) => (
        <AmountRow
          key={l.accountUid}
          testId="account-cash"
          label={
            <>
              <Anchor
                component={Link}
                to={`/accounts/${l.accountUid}`}
                c={l.closed ? 'dimmed' : undefined}
              >
                {l.name}
              </Anchor>
              {l.closed && (
                <Text span c="dimmed" ml="xs">
                  {t('accounts.closedTag')}
                </Text>
              )}
            </>
          }
          amount={money(l.balanceCents, l.currency, units, locale)}
        />
      ))}
      {a.cashCents !== 0 && (
        <AmountRow
          testId="account-cash"
          label={t('investments.ownCash')}
          amount={money(a.cashCents, a.currency, units, locale)}
        />
      )}
      <AmountRow
        testId="account-sum"
        label={t('investments.value')}
        amount={money(a.valueCents, a.currency, units, locale)}
        total
      />
    </>
  )
}

function ValuationForm({
  account,
  units,
  locale,
}: {
  account: InvestmentAccount
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  const create = useCreateValuation()
  const [postedOn, setPostedOn] = useState(today())
  const [value, setValue] = useState('')
  useUnsaved(value !== '')
  // A value typed keeps the currency it was typed in, so that the server can refuse it once the
  // account is in another.
  const [currency, setCurrency] = useState(account.currency)
  if (currency !== account.currency && !value.trim()) setCurrency(account.currency)
  const [invalid, setInvalid] = useState(false)
  // One uid per attempt: kept while the same request is sent again (after an error), new once it has
  // been recorded or when the request changes, so a retry cannot make a second valuation.
  const attempt = useRef<{ uid: string; postedOn: string; valueCents: number } | null>(null)

  const submit = () => {
    const valueCents = parseAmount(value, units(currency), locale)
    if (valueCents === null || !postedOn) {
      setInvalid(true)
      return
    }
    setInvalid(false)
    const prev = attempt.current
    const uid =
      prev && prev.postedOn === postedOn && prev.valueCents === valueCents ? prev.uid : newUid()
    attempt.current = { uid, postedOn, valueCents }
    create.mutate(
      { accountUid: account.uid, uid, postedOn, valueCents, currencyCode: currency },
      {
        onSuccess: () => {
          attempt.current = null
          setValue('')
        },
      },
    )
  }

  return (
    <Stack gap="xs">
      <Group
        align="flex-end"
        component="form"
        onSubmit={(e) => {
          e.preventDefault()
          submit()
        }}
      >
        <TextInput
          type="date"
          label={t('investments.valuationDate')}
          value={postedOn}
          onChange={(e) => setPostedOn(e.currentTarget.value)}
        />
        <TextInput
          label={t('investments.valuationIn', { currency })}
          value={value}
          onChange={(e) => setValue(e.currentTarget.value)}
          error={invalid ? t('investments.valueInvalid') : undefined}
        />
        <Button type="submit" loading={create.isPending}>
          {t('investments.recordValuation')}
        </Button>
      </Group>
      {create.isError && (
        <Alert color="red" role="alert">
          {errorText(t, create.error)}
        </Alert>
      )}
    </Stack>
  )
}

/** One account, as a row group of the page's table. */
function AccountGroup({
  account: a,
  units,
  locale,
  collapsed,
  onToggle,
}: {
  account: InvestmentAccount
  units: MinorUnits
  locale?: string
  collapsed: boolean
  onToggle: () => void
}) {
  const { t } = useTranslation()
  const total = (cents: number | null | undefined) => (
    <Table.Th ta="right" className={classes.amount}>
      {money(cents, a.currency, units, locale)}
    </Table.Th>
  )
  const totals = (
    <>
      {total(a.marketValueCents)}
      {total(a.costBasisCents)}
      {total(a.unrealisedGainCents)}
      {total(a.realisedGainCents)}
    </>
  )
  const heading = (
    <Group gap="xs" wrap="nowrap">
      <CollapseButton name={a.name} collapsed={collapsed} onToggle={onToggle} />
      <Title order={2} size="h4" className={classes.name}>
        <Text span inherit c={a.closed ? 'dimmed' : undefined}>
          {a.name}
        </Text>
        {a.closed && (
          <Text span c="dimmed" ml="xs">
            {t('accounts.closedTag')}
          </Text>
        )}
      </Title>
    </Group>
  )
  const value = (
    <Text fw="normal" data-testid="account-value">
      <Trans
        t={t}
        i18nKey="investments.accountValue"
        components={[money(a.valueCents, a.currency, units, locale)]}
      />
    </Text>
  )
  // The heading keeps its place in the first row, open or collapsed: its button keeps the focus.
  return (
    <Table.Tbody aria-label={a.name}>
      <Table.Tr data-testid={collapsed ? 'account-total' : undefined}>
        <Table.Th
          colSpan={collapsed ? 1 : COLUMNS}
          scope={collapsed ? 'row' : 'rowgroup'}
          className={collapsed ? undefined : classes.groupHeading}
        >
          <Flex
            direction={collapsed ? 'column' : 'row'}
            justify={collapsed ? undefined : 'space-between'}
            align={collapsed ? 'flex-start' : 'center'}
            wrap={collapsed ? 'nowrap' : 'wrap'}
            gap={collapsed ? 0 : 'md'}
            className={collapsed ? undefined : classes.across}
          >
            {heading}
            {value}
          </Flex>
        </Table.Th>
        {collapsed && (
          <>
            <Table.Th />
            <Table.Th />
            {a.valueOnly ? <Table.Th colSpan={4} /> : totals}
            <Table.Th />
          </>
        )}
      </Table.Tr>
      {a.valueOnly ? (
        // Hidden rather than removed: the form holds what was typed, and the uid of a failed attempt.
        <Table.Tr display={collapsed ? 'none' : undefined}>
          <Table.Td colSpan={COLUMNS}>
            <Stack gap="xs" className={classes.across}>
              <Text c="dimmed">
                {a.valuedOn
                  ? t('investments.valuedOn', { date: formatDate(a.valuedOn, locale) })
                  : t('investments.neverValued')}
              </Text>
              {!a.closed && <ValuationForm account={a} units={units} locale={locale} />}
            </Stack>
          </Table.Td>
        </Table.Tr>
      ) : collapsed ? null : (
        <>
          {a.holdings.map((h) => (
            <HoldingRow key={h.securityUid} holding={h} account={a} units={units} locale={locale} />
          ))}
          <Table.Tr data-testid="account-total">
            <Table.Th scope="row">{t('accounts.total')}</Table.Th>
            <Table.Th />
            <Table.Th />
            {totals}
            <Table.Th />
          </Table.Tr>
          <CashRows account={a} units={units} locale={locale} />
        </>
      )}
    </Table.Tbody>
  )
}

/** The accounts and their holdings: one table, so that the columns line up between accounts. */
function AccountsTable({
  accounts,
  units,
  locale,
  collapse,
}: {
  accounts: InvestmentAccount[]
  units: MinorUnits
  locale?: string
  collapse: ReturnType<typeof useCollapsed>
}) {
  const { t } = useTranslation()
  const heading = (label: string) => (
    <Table.Th ta="right" className={classes.wide}>
      {label}
    </Table.Th>
  )
  return (
    <Table>
      {accounts.some((a) => !a.valueOnly) && (
        <Table.Thead>
          <Table.Tr>
            <Table.Th className={classes.nameHeading}>{t('investments.security')}</Table.Th>
            {heading(t('investments.quantity'))}
            {heading(t('investments.price'))}
            {heading(t('investments.marketValue'))}
            {heading(t('investments.costBasis'))}
            {heading(t('investments.unrealised'))}
            {heading(t('investments.realised'))}
            <Table.Th />
          </Table.Tr>
        </Table.Thead>
      )}
      {accounts.map((a) => (
        <AccountGroup
          key={a.uid}
          account={a}
          units={units}
          locale={locale}
          collapsed={collapse.isCollapsed(a.uid)}
          onToggle={() => collapse.toggle(a.uid)}
        />
      ))}
    </Table>
  )
}

function GrandTotals({
  accounts,
  units,
  locale,
}: {
  accounts: InvestmentAccount[]
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  const held = accounts.filter((a) => !a.valueOnly)
  const valued = accounts.filter((a) => a.valueOnly)
  // Each balance counts under its own currency; a linked account can be in another one.
  const cash = held.flatMap((a) => [
    { currency: a.currency, cents: a.cashCents },
    ...a.linkedCash.map((l) => ({ currency: l.currency, cents: l.balanceCents })),
  ])
  // Market value, cash and the accounts kept by valuation add up to the value.
  const rows = [
    { key: 'value', label: t('investments.value'), sums: totalsBy(accounts, (a) => a.valueCents) },
    {
      key: 'market',
      label: t('investments.marketValue'),
      sums: totalsBy(held, (a) => a.marketValueCents),
    },
    {
      key: 'cash',
      label: t('investments.cash'),
      sums: totalsBy(cash, (c) => c.cents),
    },
    {
      key: 'valued',
      label: t('investments.keptByValuation'),
      sums: totalsBy(valued, (a) => a.valueCents),
    },
    {
      key: 'unrealised',
      label: t('investments.unrealised'),
      sums: totalsBy(held, (a) => a.unrealisedGainCents),
    },
    {
      key: 'realised',
      label: t('investments.realised'),
      sums: totalsBy(held, (a) => a.realisedGainCents),
    },
  ]
  return (
    <Stack gap="xs" component="section" aria-label={t('investments.totals')}>
      <Title order={2} size="h4">
        {t('investments.totals')}
      </Title>
      <Table>
        <Table.Tbody>
          {rows.flatMap((r) =>
            r.sums.map(([currency, sum]) => (
              <Table.Tr key={`${r.key}:${currency}`} data-testid={`grand-${r.key}`}>
                <Table.Th>{r.label}</Table.Th>
                <Table.Td>{currency}</Table.Td>
                <Table.Td ta="right">
                  {sum === null ? (
                    UNKNOWN
                  ) : (
                    <Amount cents={sum} currency={currency} units={units} locale={locale} />
                  )}
                </Table.Td>
              </Table.Tr>
            )),
          )}
        </Table.Tbody>
      </Table>
    </Stack>
  )
}

export function InvestmentsPage() {
  const { t } = useTranslation()
  const { data, isPending, isError } = useInvestments()
  const units = useMinorUnits()
  const [showClosed, setShowClosed] = useState(false)
  const locale = useFormatLocale()
  const collapse = useCollapsed('money-redux.investments.collapsed')

  if (isPending || units.isPending) return <Loader aria-label={t('investments.loading')} />
  if (isError || units.isError) return <Alert color="red">{t('investments.failed')}</Alert>

  const shown = data.filter((a) => showClosed || !a.closed)
  return (
    <Stack>
      <Group justify="space-between">
        <Title order={1}>{t('investments.title')}</Title>
        <Group>
          {shown.length > 0 && (
            <CollapseAllButton
              collapsed={shown.every((a) => collapse.isCollapsed(a.uid))}
              onCollapse={() => collapse.collapseAll(data.map((a) => a.uid))}
              onExpand={collapse.expandAll}
            />
          )}
          <Switch
            label={t('accounts.showClosed')}
            checked={showClosed}
            onChange={(e) => setShowClosed(e.currentTarget.checked)}
          />
        </Group>
      </Group>
      {collapse.notKept && <Alert color="yellow">{t('collapse.notRemembered')}</Alert>}
      {shown.length === 0 && <Text c="dimmed">{t('investments.empty')}</Text>}
      {shown.length > 0 && <GrandTotals accounts={shown} units={units.data} locale={locale} />}
      {shown.length > 0 && (
        <AccountsTable accounts={shown} units={units.data} locale={locale} collapse={collapse} />
      )}
      <SecuritiesSection />
    </Stack>
  )
}
