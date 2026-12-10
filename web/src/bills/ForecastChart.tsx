import { useComputedColorScheme } from '@mantine/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, MarkPointComponent, TooltipComponent } from 'echarts/components'
import * as echarts from 'echarts/core'
import { SVGRenderer } from 'echarts/renderers'
import { useEffect, useMemo, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import { useFormatLocale } from '../settings/FormatSettings'
import { lowPoints, type Forecast } from './forecast'

echarts.use([LineChart, GridComponent, TooltipComponent, MarkPointComponent, SVGRenderer])

/**
 * The chart options for a forecast. Balances are plotted as numbers of minor units, which are
 * exact below 2^53; every label and tooltip is formatted from the integer cents with `Intl`.
 */
export function forecastOption(
  forecast: Forecast,
  seriesName: string,
  lowName: string,
  digits: number,
  locale: string | undefined,
  dark: boolean,
) {
  const days = forecast.days ?? []
  const money = (cents: number) => formatMoney(cents, forecast.currency ?? '', digits, locale)
  const date = dateFormatter(locale)
  const lows = lowPoints(days)
  return {
    animation: false,
    textStyle: { color: dark ? '#c9c9c9' : '#444' },
    grid: { left: 90, right: 24, top: 24, bottom: 32 },
    tooltip: { trigger: 'axis', valueFormatter: (v: unknown) => money(Number(v)) },
    xAxis: {
      type: 'category',
      data: days.map((d) => d.on),
      axisLabel: { formatter: (v: string) => date(v) },
      axisPointer: { label: { formatter: (p: { value: string }) => date(p.value) } },
    },
    yAxis: {
      type: 'value',
      // Ticks stay whole cents: the money formatter takes integers only.
      minInterval: 1,
      axisLabel: { formatter: (v: number) => money(v) },
    },
    series: [
      {
        name: seriesName,
        type: 'line',
        step: 'end',
        showSymbol: false,
        data: days.map((d) => d.balanceCents),
        markPoint: {
          symbol: 'circle',
          symbolSize: 12,
          itemStyle: { color: '#d93a2f' },
          label: { show: false },
          tooltip: {
            formatter: (p: { name?: string; value?: unknown }) =>
              `${lowName}: ${date(p.name ?? '')} ${money(Number(p.value))}`,
          },
          data: lows.map((d) => ({
            name: d.on,
            coord: [d.on, d.balanceCents],
            value: d.balanceCents,
          })),
        },
      },
    ],
  }
}

/** `digits` is the forecast currency's minor units in the book. */
export function ForecastChart({ forecast, digits }: { forecast: Forecast; digits: number }) {
  const { t } = useTranslation()
  const dark = useComputedColorScheme('light') === 'dark'
  const host = useRef<HTMLDivElement>(null)
  const chart = useRef<echarts.ECharts | null>(null)
  const locale = useFormatLocale()
  const option = useMemo(
    () =>
      forecastOption(
        forecast,
        t('bills.forecast.balance'),
        t('bills.forecast.low'),
        digits,
        locale,
        dark,
      ),
    [forecast, t, digits, locale, dark],
  )

  useEffect(() => {
    if (!host.current) return
    const c = echarts.init(host.current, undefined, { renderer: 'svg' })
    chart.current = c
    c.setOption(option, true)
    const resize = () => c.resize()
    window.addEventListener('resize', resize)
    return () => {
      window.removeEventListener('resize', resize)
      c.dispose()
      chart.current = null
    }
    // The chart is created once; the next effect applies each new option.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])
  useEffect(() => {
    chart.current?.setOption(option, true)
  }, [option])

  return (
    <div
      ref={host}
      role="img"
      aria-label={t('bills.forecast.chartLabel')}
      style={{ width: '100%', height: 320 }}
    />
  )
}
