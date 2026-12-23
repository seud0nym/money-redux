import { Anchor, Loader, Text } from '@mantine/core'
import { Suspense, lazy, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { ForecastNotices, ForecastStatus } from '../bills/ForecastNotices'
import { readForecastChoice } from '../bills/forecastChoice'
import { useForecastView } from '../bills/useForecastView'
import { dateFormatter } from '../lib/date'

// ECharts comes with the chart, so it loads apart from the rest of the page.
const ForecastChart = lazy(() =>
  import('../bills/ForecastChart').then((m) => ({ default: m.ForecastChart })),
)

const DAYS = 90

/** The next 90 days for the accounts last picked on the Bills page, which has the picker. */
export function ForecastPanel() {
  const { t } = useTranslation()
  const [read] = useState(readForecastChoice)
  const view = useForecastView(read.choice, DAYS)
  const { f, names, digits, money, locale } = view
  const date = dateFormatter(locale)

  return (
    <>
      <ForecastStatus view={view} notKept={read.failed} />
      {f && (
        <>
          <Text c="dimmed">
            {t('home.forecast.period', {
              from: date(f.fromOn ?? ''),
              to: date(f.untilOn ?? ''),
            })}
          </Text>
          <Text>
            {t('bills.forecast.summary', {
              start: money(f.startBalanceCents),
              end: money(f.endBalanceCents),
            })}
          </Text>
          <ForecastNotices forecast={f} names={names} />
          <Suspense fallback={<Loader aria-label={t('bills.loading')} />}>
            <ForecastChart forecast={f} names={names} digits={digits} />
          </Suspense>
        </>
      )}
      <Anchor component={Link} to="/bills#forecast">
        {t('home.forecast.full')}
      </Anchor>
    </>
  )
}
