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
} from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import type { components } from '../api/schema'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount } from '../app/Amount'
import type { MinorUnits } from '../lib/currency'
import { useFormatLocale } from '../settings/FormatSettings'
import { FavouriteStar } from './FavouriteStar'
import { useAccounts } from './useAccounts'

type Account = components['schemas']['AccountSummary']

interface Section {
  key: string
  title: string
  accounts: Account[]
}

/** Per-currency totals as exact integers: a group can hold accounts in more than one currency. */
function totals(accounts: Account[]) {
  const sums = new Map<string, { balance: bigint; cleared: bigint }>()
  for (const a of accounts) {
    const currency = a.currency ?? ''
    const sum = sums.get(currency) ?? { balance: 0n, cleared: 0n }
    sum.balance += BigInt(a.balanceCents)
    sum.cleared += BigInt(a.clearedBalanceCents)
    sums.set(currency, sum)
  }
  return [...sums.entries()]
}

function AccountSection({
  section,
  units,
  locale,
}: {
  section: Section
  units: MinorUnits
  locale?: string
}) {
  const money = (cents: bigint | number, currency: string) => (
    <Amount cents={cents} currency={currency} units={units} locale={locale} />
  )
  const { t } = useTranslation()
  return (
    <Stack gap="xs" component="section" aria-label={section.title}>
      <Title order={2} size="h4">
        {section.title}
      </Title>
      <Table>
        <Table.Thead>
          <Table.Tr>
            <Table.Th>{t('accounts.name')}</Table.Th>
            <Table.Th ta="right">{t('accounts.balance')}</Table.Th>
            <Table.Th ta="right">{t('accounts.cleared')}</Table.Th>
            <Table.Th />
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {section.accounts.map((a) => (
            <Table.Tr key={a.uid}>
              <Table.Td>
                <FavouriteStar uid={a.uid ?? ''} name={a.name ?? ''} favourite={a.favourite} />
                <Anchor component={Link} to={`/accounts/${a.uid}`}>
                  {a.name}
                </Anchor>
                {a.closed && (
                  <Text span c="dimmed" ml="xs">
                    {t('accounts.closedTag')}
                  </Text>
                )}
              </Table.Td>
              <Table.Td ta="right">{money(a.balanceCents, a.currency ?? '')}</Table.Td>
              <Table.Td ta="right">{money(a.clearedBalanceCents, a.currency ?? '')}</Table.Td>
              <Table.Td ta="right">
                <Anchor
                  component={Link}
                  to={`/accounts/${a.uid}/edit`}
                  aria-label={t('accounts.editNamed', { name: a.name })}
                >
                  {t('accounts.edit')}
                </Anchor>
              </Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
        <Table.Tfoot>
          {totals(section.accounts).map(([currency, sum]) => (
            <Table.Tr key={currency} data-testid="group-total">
              <Table.Th>{t('accounts.total')}</Table.Th>
              <Table.Th ta="right">{money(sum.balance, currency)}</Table.Th>
              <Table.Th ta="right">{money(sum.cleared, currency)}</Table.Th>
              <Table.Th />
            </Table.Tr>
          ))}
        </Table.Tfoot>
      </Table>
    </Stack>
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
  const visible = (data.accounts ?? []).filter((a) => showClosed || !a.closed)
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
      {shown.map((s) => (
        <AccountSection key={s.key} section={s} units={units.data} locale={locale} />
      ))}
    </Stack>
  )
}
