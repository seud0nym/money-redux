import { Text } from '@mantine/core'
import { Trans, useTranslation } from 'react-i18next'
import { Amount } from '../app/Amount'
import type { ForecastView } from './useForecastView'

/** The total the forecast starts and ends at, a negative one in red. */
export function ForecastSummary({
  view: { f, digits, locale },
  testId,
}: {
  view: ForecastView
  testId?: string
}) {
  const { t } = useTranslation()
  if (!f) return null
  return (
    <Text data-testid={testId}>
      <Trans
        t={t}
        i18nKey="bills.forecast.summary"
        components={[f.startBalanceCents, f.endBalanceCents].map((cents, i) => (
          <Amount
            key={i}
            cents={cents}
            currency={f.currency ?? ''}
            units={digits}
            locale={locale}
          />
        ))}
      />
    </Text>
  )
}
