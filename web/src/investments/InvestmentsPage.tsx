import {
  Alert,
  Anchor,
  Button,
  Group,
  Loader,
  Modal,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { IconCoin } from '@tabler/icons-react'
import { useRef, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { errorText } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { parseAmount } from '../lib/amount'
import { UNKNOWN_AMOUNT as UNKNOWN } from '../app/Amount'
import { RowAction } from '../app/RowAction'
import type { MinorUnits } from '../lib/currency'
import { formatDate, today } from '../lib/date'
import { newUid } from '../lib/uid'
import { formatMoney } from '../lib/money'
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

/** A cents figure, or a dash when the server could not work it out. */
function money(
  cents: number | null | undefined,
  currency: string,
  units: MinorUnits,
  locale?: string,
): string {
  return cents == null ? UNKNOWN : formatMoney(cents, currency, units(currency), locale)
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
        {h.securityName}
        {h.symbol && (
          <Text span c="dimmed" ml="xs">
            {h.symbol}
          </Text>
        )}
      </Table.Td>
      <Table.Td ta="right">{formatScaled(h.quantityE8, 8, locale)}</Table.Td>
      <Table.Td ta="right">
        {h.priceE10 == null ? UNKNOWN : formatScaled(h.priceE10, 10, locale, 2, 10)}
        {h.priceOn && (
          <Text span c="dimmed" size="xs" ml="xs">
            {formatDate(h.priceOn, locale)}
          </Text>
        )}
      </Table.Td>
      <Table.Td ta="right">{money(h.marketValueCents, h.currency, units, locale)}</Table.Td>
      <Table.Td ta="right">{money(h.costBasisCents, account.currency, units, locale)}</Table.Td>
      <Table.Td ta="right">
        {money(h.unrealisedGainCents, account.currency, units, locale)}
      </Table.Td>
      <Table.Td ta="right">{money(h.realisedGainCents, account.currency, units, locale)}</Table.Td>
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
  amount: string
  testId: string
  total?: boolean
}) {
  const Cell = total ? Table.Th : Table.Td
  return (
    <Table.Tr data-testid={testId}>
      <Cell colSpan={3}>{label}</Cell>
      <Cell ta="right">{amount}</Cell>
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
            <Anchor component={Link} to={`/accounts/${l.accountUid}`}>
              {l.name}
            </Anchor>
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

function AccountSection({
  account: a,
  units,
  locale,
}: {
  account: InvestmentAccount
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  return (
    <Stack gap="xs" component="section" aria-label={a.name}>
      <Group justify="space-between">
        <Title order={2} size="h4">
          {a.name}
          {a.closed && (
            <Text span c="dimmed" ml="xs">
              {t('accounts.closedTag')}
            </Text>
          )}
        </Title>
        <Text data-testid="account-value">
          {t('investments.accountValue', { value: money(a.valueCents, a.currency, units, locale) })}
        </Text>
      </Group>
      {a.valueOnly ? (
        <Stack gap="xs">
          <Text c="dimmed">
            {a.valuedOn
              ? t('investments.valuedOn', { date: formatDate(a.valuedOn, locale) })
              : t('investments.neverValued')}
          </Text>
          {!a.closed && <ValuationForm account={a} units={units} locale={locale} />}
        </Stack>
      ) : (
        <Table>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t('investments.security')}</Table.Th>
              <Table.Th ta="right">{t('investments.quantity')}</Table.Th>
              <Table.Th ta="right">{t('investments.price')}</Table.Th>
              <Table.Th ta="right">{t('investments.marketValue')}</Table.Th>
              <Table.Th ta="right">{t('investments.costBasis')}</Table.Th>
              <Table.Th ta="right">{t('investments.unrealised')}</Table.Th>
              <Table.Th ta="right">{t('investments.realised')}</Table.Th>
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {a.holdings.map((h) => (
              <HoldingRow
                key={h.securityUid}
                holding={h}
                account={a}
                units={units}
                locale={locale}
              />
            ))}
          </Table.Tbody>
          <Table.Tfoot>
            <Table.Tr data-testid="account-total">
              <Table.Th>{t('accounts.total')}</Table.Th>
              <Table.Th />
              <Table.Th />
              <Table.Th ta="right">{money(a.marketValueCents, a.currency, units, locale)}</Table.Th>
              <Table.Th ta="right">{money(a.costBasisCents, a.currency, units, locale)}</Table.Th>
              <Table.Th ta="right">
                {money(a.unrealisedGainCents, a.currency, units, locale)}
              </Table.Th>
              <Table.Th ta="right">
                {money(a.realisedGainCents, a.currency, units, locale)}
              </Table.Th>
              <Table.Th />
            </Table.Tr>
            <CashRows account={a} units={units} locale={locale} />
          </Table.Tfoot>
        </Table>
      )}
    </Stack>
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
                  {sum === null ? UNKNOWN : formatMoney(sum, currency, units(currency), locale)}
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

  if (isPending || units.isPending) return <Loader aria-label={t('investments.loading')} />
  if (isError || units.isError) return <Alert color="red">{t('investments.failed')}</Alert>

  const shown = data.filter((a) => showClosed || !a.closed)
  return (
    <Stack>
      <Group justify="space-between">
        <Title order={1}>{t('investments.title')}</Title>
        <Switch
          label={t('accounts.showClosed')}
          checked={showClosed}
          onChange={(e) => setShowClosed(e.currentTarget.checked)}
        />
      </Group>
      {shown.length === 0 && <Text c="dimmed">{t('investments.empty')}</Text>}
      {shown.length > 0 && <GrandTotals accounts={shown} units={units.data} locale={locale} />}
      {shown.map((a) => (
        <AccountSection key={a.uid} account={a} units={units.data} locale={locale} />
      ))}
      <SecuritiesSection />
    </Stack>
  )
}
