import { useComputedColorScheme } from '@mantine/core'
import { LineChart } from 'echarts/charts'
import {
  GridComponent,
  LegendComponent,
  MarkPointComponent,
  TooltipComponent,
} from 'echarts/components'
import * as echarts from 'echarts/core'
import { SVGRenderer } from 'echarts/renderers'
import { useEffect, useMemo, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import { useFormatLocale } from '../settings/FormatSettings'
import { lowPoints, type ForecastSet } from './forecast'

echarts.use([
  LineChart,
  GridComponent,
  LegendComponent,
  TooltipComponent,
  MarkPointComponent,
  SVGRenderer,
])

const TOTAL_KEY = 'total'
const ACCOUNT_KEY = 'account:'

function escapeHtml(text: string): string {
  return text.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`)
}

/** What the chart's option needs besides the forecast: names, labels and formatting. */
export interface ForecastOptionInput {
  /** The name to show for each account uid. */
  names: ReadonlyMap<string, string>
  totalName: string
  lowName: string
  /** The currency's minor units (see `useMinorUnits`). */
  digits: (currency: string) => number
  locale: string | undefined
  dark: boolean
}

/**
 * The chart options for a forecast: a line for the total and one for each account, each toggled
 * from the legend. An account outside the total's currency starts hidden, as its balances do not
 * share the total's scale. Balances are plotted as numbers of minor units, which are exact below
 * 2^53; every label and tooltip is formatted from the integer cents with `Intl`.
 */
export function forecastOption(forecast: ForecastSet, input: ForecastOptionInput) {
  const { names, totalName, lowName, digits, locale, dark } = input
  const days = forecast.days ?? []
  const baseCurrency = forecast.currency ?? ''
  const moneyIn = (currency: string) => (cents: number) =>
    formatMoney(cents, currency, digits(currency), locale)
  const money = moneyIn(baseCurrency)
  const date = dateFormatter(locale)
  const lows = lowPoints(days)
  const accounts = (forecast.accounts ?? []).map((a) => ({
    uid: a.accountUid ?? '',
    // The series name is a key no account name can equal; labels map it back for display.
    key: `${ACCOUNT_KEY}${a.accountUid ?? ''}`,
    label: names.get(a.accountUid ?? '') ?? a.accountUid ?? '',
    currency: a.currency ?? baseCurrency,
    inTotal: a.inTotal,
    days: a.days ?? [],
  }))
  const labels = new Map([
    [TOTAL_KEY, totalName],
    ...accounts.map((a) => [a.key, a.label] as const),
  ])
  const formatters = new Map([
    [TOTAL_KEY, money],
    ...accounts.map((a) => [a.key, moneyIn(a.currency)] as const),
  ])
  return {
    animation: false,
    textStyle: { color: dark ? '#c9c9c9' : '#444' },
    legend: {
      top: 0,
      type: 'scroll',
      textStyle: { color: dark ? '#c9c9c9' : '#444' },
      formatter: (key: string) => labels.get(key) ?? key,
      selected: Object.fromEntries(accounts.filter((a) => !a.inTotal).map((a) => [a.key, false])),
    },
    grid: { left: 90, right: 24, top: 40, bottom: 32 },
    tooltip: {
      trigger: 'axis',
      // Rows are built here, from the key, so a label is shown and money is in each line's currency.
      formatter: (params: { axisValue?: string; seriesName?: string; value?: unknown }[]) =>
        [
          escapeHtml(date(String(params[0]?.axisValue ?? ''))),
          ...params.map(
            (p) =>
              `${escapeHtml(labels.get(p.seriesName ?? '') ?? '')}: ${formatters.get(p.seriesName ?? '')?.(Number(p.value)) ?? ''}`,
          ),
        ].join('<br/>'),
    },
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
        name: TOTAL_KEY,
        type: 'line',
        step: 'end',
        showSymbol: false,
        lineStyle: { width: 3 },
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
      ...accounts.map((a) => ({
        name: a.key,
        type: 'line',
        step: 'end',
        showSymbol: false,
        lineStyle: { width: 1.5 },
        data: a.days.map((d) => d.balanceCents),
      })),
    ],
  }
}

export interface ForecastChartProps {
  forecast: ForecastSet
  /** The name to show for each account uid. */
  names: ReadonlyMap<string, string>
  digits: (currency: string) => number
}

export function ForecastChart({ forecast, names, digits }: ForecastChartProps) {
  const { t } = useTranslation()
  const dark = useComputedColorScheme('light') === 'dark'
  const host = useRef<HTMLDivElement>(null)
  const chart = useRef<echarts.ECharts | null>(null)
  const locale = useFormatLocale()
  const option = useMemo(
    () =>
      forecastOption(forecast, {
        names,
        totalName: t('bills.forecast.total'),
        lowName: t('bills.forecast.low'),
        digits,
        locale,
        dark,
      }),
    [forecast, names, t, digits, locale, dark],
  )

  useEffect(() => {
    if (!host.current) return
    const c = echarts.init(host.current, undefined, { renderer: 'svg' })
    chart.current = c
    c.setOption(option, true)
    // Watches the element, not the window: a panel or column can change width on its own.
    const watch = new ResizeObserver(() => c.resize())
    watch.observe(host.current)
    return () => {
      watch.disconnect()
      c.dispose()
      chart.current = null
    }
    // The chart is created once; the next effect applies each new option.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])
  useEffect(() => {
    const c = chart.current
    if (!c) return
    // New data must not undo what the user switched on or off in the legend.
    const shown = (
      c.getOption() as { legend?: { selected?: Record<string, boolean> }[] } | undefined
    )?.legend?.[0]?.selected
    c.setOption(
      shown
        ? {
            ...option,
            legend: { ...option.legend, selected: { ...option.legend.selected, ...shown } },
          }
        : option,
      true,
    )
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
