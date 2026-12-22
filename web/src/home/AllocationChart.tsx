import { useComputedColorScheme } from '@mantine/core'
import { PieChart } from 'echarts/charts'
import { TooltipComponent } from 'echarts/components'
import * as echarts from 'echarts/core'
import { SVGRenderer } from 'echarts/renderers'
import { useEffect, useRef } from 'react'
import { useTranslation } from 'react-i18next'

echarts.use([PieChart, TooltipComponent, SVGRenderer])

export interface Slice {
  name: string
  cents: number
  color: string
}

function escapeHtml(text: string): string {
  return text.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`)
}

/** The chart options. The pie has no labels of its own: the panel's legend names each slice. */
export function allocationOption(slices: Slice[], money: (cents: number) => string, dark: boolean) {
  return {
    animation: false,
    tooltip: {
      trigger: 'item',
      formatter: (p: { name?: string; value?: unknown }) =>
        `${escapeHtml(p.name ?? '')}: ${escapeHtml(money(Number(p.value)))}`,
    },
    series: [
      {
        type: 'pie',
        radius: '90%',
        label: { show: false },
        // A gap of the surface colour keeps neighbouring slices apart.
        itemStyle: { borderColor: dark ? '#242424' : '#fff', borderWidth: 2 },
        data: slices.map((s) => ({ name: s.name, value: s.cents, itemStyle: { color: s.color } })),
      },
    ],
  }
}

export function AllocationChart({
  slices,
  money,
}: {
  slices: Slice[]
  money: (cents: number) => string
}) {
  const { t } = useTranslation()
  const dark = useComputedColorScheme('light') === 'dark'
  const host = useRef<HTMLDivElement>(null)
  const chart = useRef<echarts.ECharts | null>(null)

  useEffect(() => {
    if (!host.current) return
    const c = echarts.init(host.current, undefined, { renderer: 'svg' })
    chart.current = c
    // Watches the element, not the window: a panel or column can change width on its own.
    const watch = new ResizeObserver(() => c.resize())
    watch.observe(host.current)
    return () => {
      watch.disconnect()
      c.dispose()
      chart.current = null
    }
  }, [])
  useEffect(() => {
    chart.current?.setOption(allocationOption(slices, money, dark), true)
  }, [slices, money, dark])

  return (
    <div
      ref={host}
      role="img"
      aria-label={t('home.allocation.chartLabel')}
      style={{ width: '100%', height: 240 }}
    />
  )
}
