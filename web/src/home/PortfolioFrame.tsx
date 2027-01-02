import { Alert, Anchor, Loader, Text } from '@mantine/core'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { isNoBaseCurrency, readFailure } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import type { components } from '../api/schema'
import type { MinorUnits } from '../lib/currency'
import { usePortfolio } from './usePortfolio'

export type Portfolio = components['schemas']['Portfolio']

/** What the two investment panels share: loading, failure, no accounts and the link. */
export function PortfolioFrame({
  children,
}: {
  children: (data: Portfolio, units: MinorUnits) => ReactNode
}) {
  const { t } = useTranslation()
  const portfolio = usePortfolio()
  const units = useMinorUnits()

  if (portfolio.isPending || units.isPending) {
    return <Loader aria-label={t('home.investments.loading')} />
  }
  const link = (
    <Anchor component={Link} to="/investments">
      {t('home.investments.all')}
    </Anchor>
  )
  if (isNoBaseCurrency(portfolio.error) && !units.isError) {
    return (
      <>
        <Text c="dimmed">{t('errors.NO_BASE_CURRENCY')}</Text>
        {link}
      </>
    )
  }
  if (portfolio.isError || units.isError) {
    return (
      <Alert color="red">{readFailure(t, t('home.investments.failed'), portfolio.error)}</Alert>
    )
  }
  const { data } = portfolio
  const none = data.accounts === 0 && (data.valueOnly?.accounts ?? 0) === 0
  return (
    <>
      {none ? <Text c="dimmed">{t('home.investments.none')}</Text> : children(data, units.data)}
      {link}
    </>
  )
}
