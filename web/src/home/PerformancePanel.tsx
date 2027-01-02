import { Stack, Text, Title } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import type { components } from '../api/schema'
import type { MinorUnits } from '../lib/currency'
import { formatUnitPrice } from '../lib/money'
import { formatPercentE6 } from '../lib/scaled'
import { useFormatLocale } from '../settings/FormatSettings'
import { PortfolioFrame, type Portfolio } from './PortfolioFrame'

type Security = components['schemas']['PortfolioSecurity']

function Ranked({ security, units }: { security: Security; units: MinorUnits }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const gain = security.gainE6 ?? 0
  const currency = security.currency ?? ''
  const percent = formatPercentE6(Math.abs(gain), locale)
  return (
    <div>
      <Text style={{ overflowWrap: 'anywhere' }}>{security.securityName}</Text>
      <Text c={gain > 0 ? 'green' : gain < 0 ? 'red' : undefined}>
        {gain === 0
          ? t('home.performance.unchanged')
          : t(gain > 0 ? 'home.performance.up' : 'home.performance.down', { percent })}
      </Text>
      {security.averageCostE10 != null && (
        <Text size="sm" c="dimmed">
          {t('home.performance.averageCost', {
            amount: formatUnitPrice(security.averageCostE10, currency, units(currency), locale),
          })}
        </Text>
      )}
    </div>
  )
}

function Performance({ data, units }: { data: Portfolio; units: MinorUnits }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const securities = data.securities ?? []
  // Best first; equal gains keep the server's order.
  const ranked = securities
    .filter((s) => s.gainE6 != null)
    .sort((a, b) => (b.gainE6 ?? 0) - (a.gainE6 ?? 0))
  // A short position has no cost to know. One in another currency is not marked NEGATIVE, so the
  // quantity is checked too.
  const unknown = securities.filter(
    (s) => s.costBasisCents == null && s.leftOut !== 'NEGATIVE' && BigInt(s.quantityE8 ?? 0) >= 0n,
  )

  return (
    <>
      {ranked.length === 0 && <Text c="dimmed">{t('home.performance.none')}</Text>}
      {ranked.length === 1 && <Ranked security={ranked[0]} units={units} />}
      {ranked.length > 1 && (
        <Stack gap="sm">
          <div>
            <Title order={3} size="h5">
              {t('home.performance.best')}
            </Title>
            <Ranked security={ranked[0]} units={units} />
          </div>
          <div>
            <Title order={3} size="h5">
              {t('home.performance.poorest')}
            </Title>
            <Ranked security={ranked[ranked.length - 1]} units={units} />
          </div>
        </Stack>
      )}
      {unknown.length > 0 && (
        <Text size="sm" c="dimmed">
          {t('home.performance.unknownCost', {
            count: unknown.length,
            number: new Intl.NumberFormat(locale).format(unknown.length),
          })}
        </Text>
      )}
    </>
  )
}

export function PerformancePanel() {
  return (
    <PortfolioFrame>{(data, units) => <Performance data={data} units={units} />}</PortfolioFrame>
  )
}
