import {
  Alert,
  Anchor,
  Button,
  Group,
  Loader,
  Stack,
  Switch,
  Table,
  Text,
  Title,
  Tooltip,
  UnstyledButton,
} from '@mantine/core'
import { IconPencil } from '@tabler/icons-react'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import type { components } from '../api/schema'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount } from '../app/Amount'
import { TOOLTIP_EVENTS } from '../app/iconButton'
import classes from '../app/listTable.module.css'
import { RowAction } from '../app/RowAction'
import type { MinorUnits } from '../lib/currency'
import { formatScaled } from '../lib/scaled'
import { useFormatLocale } from '../settings/FormatSettings'
import { FavouriteStar } from './FavouriteStar'
import { repeatedCash, shownAvailableCents, shownCents, withoutCountedCash } from './accountValue'
import { useAccounts } from './useAccounts'

type Account = components['schemas']['AccountSummary']

interface Section {
  key: string
  title: string
  accounts: Account[]
}

/**
 * Per-currency totals as exact integers: a group can hold accounts in more than one currency. An
 * account of unknown value is counted in `unknown`, not in either total, which is null when no
 * account has a known one. Cash that several values count is added up once. `all` is every account of
 * the book.
 */
function totals(accounts: Account[], all: Account[]) {
  const sums = new Map<
    string,
    { balance: bigint | null; available: bigint | null; unknown: number }
  >()
  for (const a of accounts) {
    const currency = a.currency ?? ''
    const sum = sums.get(currency) ?? { balance: null, available: null, unknown: 0 }
    const balance = shownCents(a)
    const available = shownAvailableCents(a)
    if (balance === null || available === null) sum.unknown += 1
    else {
      sum.balance = (sum.balance ?? 0n) + BigInt(balance)
      sum.available = (sum.available ?? 0n) + BigInt(available)
    }
    sums.set(currency, sum)
  }
  for (const [currency, extra] of repeatedCash(accounts, all, (c) => c.balanceCents)) {
    const sum = sums.get(currency)
    if (sum && sum.balance !== null) sum.balance -= extra
  }
  for (const [currency, extra] of repeatedCash(accounts, all, (c) => c.availableCents)) {
    const sum = sums.get(currency)
    if (sum && sum.available !== null) sum.available -= extra
  }
  return [...sums.entries()]
}

/** A column heading that says what its figure means, on hover, focus or touch. */
function ExplainedHeading({ label, hint }: { label: string; hint: string }) {
  return (
    <Table.Th ta="right" className={classes.wide}>
      <Tooltip label={hint} multiline w={260} events={{ ...TOOLTIP_EVENTS, touch: true }}>
        <UnstyledButton fz="inherit" fw="inherit">
          {label}
        </UnstyledButton>
      </Tooltip>
    </Table.Th>
  )
}

/** One group of accounts, as a row group of the page's table. */
function AccountGroup({
  section,
  all,
  units,
  locale,
}: {
  section: Section
  all: Account[]
  units: MinorUnits
  locale?: string
}) {
  const money = (cents: bigint | number | null, currency: string) => (
    <Amount cents={cents} currency={currency} units={units} locale={locale} />
  )
  const { t } = useTranslation()
  return (
    <Table.Tbody aria-label={section.title}>
      <Table.Tr>
        <Table.Th colSpan={4} scope="rowgroup" className={classes.groupHeading}>
          <Title order={2} size="h4" className={classes.across}>
            {section.title}
          </Title>
        </Table.Th>
      </Table.Tr>
      {section.accounts.map((a) => (
        <Table.Tr key={a.uid}>
          <Table.Td>
            <div className={classes.name}>
              <FavouriteStar uid={a.uid ?? ''} name={a.name ?? ''} favourite={a.favourite} />
              <Anchor component={Link} to={`/accounts/${a.uid}`}>
                {a.name}
              </Anchor>
              {a.closed && (
                <Text span c="dimmed" ml="xs">
                  {t('accounts.closedTag')}
                </Text>
              )}
            </div>
          </Table.Td>
          <Table.Td ta="right" className={classes.amount}>
            {money(shownCents(a), a.currency ?? '')}
          </Table.Td>
          <Table.Td ta="right" className={classes.amount}>
            {money(shownAvailableCents(a), a.currency ?? '')}
          </Table.Td>
          <Table.Td ta="right">
            <RowAction
              icon={IconPencil}
              label={t('accounts.editNamed', { name: a.name })}
              title={t('accounts.edit')}
              to={`/accounts/${a.uid}/edit`}
            />
          </Table.Td>
        </Table.Tr>
      ))}
      {totals(section.accounts, all).map(([currency, sum]) => (
        <Table.Tr key={currency} data-testid="group-total">
          <Table.Th scope="row">
            {t('accounts.total')}
            {sum.unknown > 0 && (
              <Text size="xs" c="dimmed">
                {t('accounts.unknownValues', {
                  count: sum.unknown,
                  number: formatScaled(sum.unknown, 0, locale),
                })}
              </Text>
            )}
          </Table.Th>
          <Table.Th ta="right" className={classes.amount}>
            {money(sum.balance, currency)}
          </Table.Th>
          <Table.Th ta="right" className={classes.amount}>
            {money(sum.available, currency)}
          </Table.Th>
          <Table.Th />
        </Table.Tr>
      ))}
    </Table.Tbody>
  )
}

export function AccountsPage() {
  const { t } = useTranslation()
  const { data, isPending, isError } = useAccounts()
  const units = useMinorUnits()
  const [showClosed, setShowClosed] = useState(false)
  const locale = useFormatLocale()

  if (isPending || units.isPending) return <Loader aria-label={t('accounts.loading')} />
  if (isError || units.isError) return <Alert color="red">{t('accounts.failed')}</Alert>

  const groups = data.groups ?? []
  const all = data.accounts ?? []
  const visible = withoutCountedCash(all).filter((a) => showClosed || !a.closed)
  const sections: Section[] = groups.map((g) => ({
    key: g.uid ?? '',
    title: g.name ?? '',
    accounts: visible.filter((a) => a.groupUid === g.uid),
  }))
  // Accounts with no group sit under a heading for their kind.
  const known = new Set(groups.map((g) => g.uid))
  const ungrouped = visible.filter((a) => !a.groupUid || !known.has(a.groupUid))
  for (const kind of new Set(ungrouped.map((a) => a.kind ?? ''))) {
    sections.push({
      key: `kind:${kind}`,
      title: t(`accounts.kind.${kind}`, { defaultValue: kind }),
      accounts: ungrouped.filter((a) => (a.kind ?? '') === kind),
    })
  }
  const shown = sections.filter((s) => s.accounts.length > 0)

  return (
    <Stack>
      <Group justify="space-between">
        <Title order={1}>{t('accounts.title')}</Title>
        <Group>
          <Switch
            label={t('accounts.showClosed')}
            checked={showClosed}
            onChange={(e) => setShowClosed(e.currentTarget.checked)}
          />
          <Button component={Link} to="/accounts/new">
            {t('accounts.new')}
          </Button>
        </Group>
      </Group>
      {shown.length === 0 && <Text c="dimmed">{t('accounts.empty')}</Text>}
      {shown.length > 0 && (
        <Table>
          <Table.Thead>
            <Table.Tr>
              <Table.Th className={classes.nameHeading}>{t('accounts.name')}</Table.Th>
              <ExplainedHeading label={t('accounts.balance')} hint={t('accounts.balanceHint')} />
              <ExplainedHeading
                label={t('accounts.available')}
                hint={t('accounts.availableHint')}
              />
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          {shown.map((s) => (
            <AccountGroup key={s.key} section={s} all={all} units={units.data} locale={locale} />
          ))}
        </Table>
      )}
    </Stack>
  )
}
