import { MantineProvider } from '@mantine/core'
import { act, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createI18n } from '../i18n'
import { TEST_MINOR_UNITS } from '../test/currencies'
import type { ForecastSet } from './forecast'
import { ForecastChart } from './ForecastChart'

// jsdom has no layout, so ECharts is replaced and only the calls to it are checked.
const chart = vi.hoisted(() => ({
  setOption: vi.fn(),
  getOption: vi.fn(),
  resize: vi.fn(),
  dispose: vi.fn(),
}))
vi.mock('echarts/core', () => ({ use: vi.fn(), init: vi.fn(() => chart) }))

class FakeResizeObserver {
  static all: FakeResizeObserver[] = []
  observed: Element[] = []
  disconnect = vi.fn()
  unobserve = vi.fn()
  callback: ResizeObserverCallback
  constructor(callback: ResizeObserverCallback) {
    this.callback = callback
    FakeResizeObserver.all.push(this)
  }
  observe(element: Element) {
    this.observed.push(element)
  }
}

// Synthetic data only.
const forecast: ForecastSet = {
  currency: 'USD',
  fromOn: '2030-12-31',
  untilOn: '2031-01-01',
  startBalanceCents: 123456,
  endBalanceCents: 777777,
  omittedTransfers: 0,
  omittedAccounts: 0,
  days: [],
  lowPoints: [],
  accounts: [],
}

const renderChart = () =>
  render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <ForecastChart forecast={forecast} names={new Map()} digits={TEST_MINOR_UNITS} />
      </I18nextProvider>
    </MantineProvider>,
  )

/** The observer watching the chart's own element (Mantine may make others). */
const observerOf = (element: Element) =>
  FakeResizeObserver.all.find((o) => o.observed.includes(element))

beforeEach(() => {
  FakeResizeObserver.all = []
  vi.clearAllMocks()
  vi.stubGlobal('ResizeObserver', FakeResizeObserver)
})
afterEach(() => vi.unstubAllGlobals())

describe('forecast chart size', () => {
  it('resizes when its element changes size, with no window resize', () => {
    renderChart()
    const host = screen.getByRole('img')
    const observer = observerOf(host)
    expect(observer).toBeDefined()
    chart.resize.mockClear()
    act(() => observer!.callback([], observer as unknown as ResizeObserver))
    expect(chart.resize).toHaveBeenCalled()
  })

  it('stops observing when unmounted', () => {
    const { unmount } = renderChart()
    const observer = observerOf(screen.getByRole('img'))
    expect(observer).toBeDefined()
    expect(observer!.disconnect).not.toHaveBeenCalled()
    unmount()
    expect(observer!.disconnect).toHaveBeenCalled()
    expect(chart.dispose).toHaveBeenCalled()
  })
})
