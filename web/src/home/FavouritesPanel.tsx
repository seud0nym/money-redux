import { Alert, Anchor, Group, Loader, Table, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { readFailure } from '../api/errors'
import { shownCents } from '../accounts/accountValue'
import { useAccounts } from '../accounts/useAccounts'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount } from '../app/Amount'
import { useFormatLocale } from '../settings/FormatSettings'

function Favourites() {
  const { t } = useTranslation()
  const { data, error, isPending, isError } = useAccounts()
  const units = useMinorUnits()
  const locale = useFormatLocale()

  if (isPending || units.isPending) return <Loader aria-label={t('accounts.loading')} />
  if (isError || units.isError)
    return <Alert color="red">{readFailure(t, t('accounts.failed'), error)}</Alert>

  const favourites = (data.accounts ?? []).filter((a) => a.favourite && !a.closed)
  if (favourites.length === 0) return <Text c="dimmed">{t('home.favourites.empty')}</Text>
  return (
    <Table>
      <Table.Thead>
        <Table.Tr>
          <Table.Th>{t('accounts.name')}</Table.Th>
          <Table.Th ta="right">{t('accounts.balance')}</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {favourites.map((a) => (
          <Table.Tr key={a.uid}>
            <Table.Td>
              <Anchor component={Link} to={`/accounts/${a.uid}`}>
                {a.name}
              </Anchor>
            </Table.Td>
            <Table.Td ta="right">
              <Amount
                cents={shownCents(a)}
                currency={a.currency ?? ''}
                units={units.data}
                locale={locale}
              />
            </Table.Td>
          </Table.Tr>
        ))}
      </Table.Tbody>
    </Table>
  )
}

export function FavouritesPanel() {
  const { t } = useTranslation()
  return (
    <>
      <Favourites />
      <Group gap="md">
        <Anchor component={Link} to="/accounts">
          {t('home.favourites.all')}
        </Anchor>
        <Anchor component={Link} to="/accounts">
          {t('home.favourites.add')}
        </Anchor>
        <Anchor component={Link} to="/accounts/new">
          {t('accounts.new')}
        </Anchor>
      </Group>
    </>
  )
}
