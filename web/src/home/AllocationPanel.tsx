import { ActionIcon, Box, Group, Loader, Stack, Text, useComputedColorScheme } from '@mantine/core'
import { Suspense, lazy, useId, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { CHART_COLORS } from '../lib/chartColors'
import { dateFormatter, today } from '../lib/date'
import type { MinorUnits } from '../lib/currency'
import { formatMoney } from '../lib/money'
import { formatPercentE6 } from '../lib/scaled'
import { useFormatLocale } from '../settings/FormatSettings'
import { allocationRows, type Holding } from './allocationRows'
import { PortfolioFrame, type Portfolio } from './PortfolioFrame'

// ECharts comes with the chart, so it loads apart from the rest of the page.
const AllocationChart = lazy(() =>
  import('./AllocationChart').then((m) => ({ default: m.AllocationChart })),
)

// One palette colour for each slice of its own, then grey for "Other".
const OTHER_COLOR = '#868e96'

const plain = { listStyle: 'none', margin: 0, padding: 0 } as const

/** One line of the legend: the slice's colour, name, share and value. */
function Line({
  name,
  color,
  shareE6,
  value,
  locale,
  children,
}: {
  name: string
  color?: string
  shareE6: number | null
  value: string
  locale?: string
  children?: ReactNode
}) {
  return (
    <Group justify="space-between" wrap="nowrap" align="flex-start" gap="sm">
      <Group gap="xs" wrap="nowrap" miw={0}>
        <Box
          aria-hidden="true"
          w={12}
          h={12}
          style={{ background: color, borderRadius: 3, flexShrink: 0 }}
        />
        <Text style={{ overflowWrap: 'anywhere' }}>{name}</Text>
        {children}
      </Group>
      <Group gap="sm" wrap="nowrap">
        <Text c="dimmed">{shareE6 === null ? null : formatPercentE6(shareE6, locale)}</Text>
        <Text>{value}</Text>
      </Group>
    </Group>
  )
}

function Allocation({ data, units }: { data: Portfolio; units: MinorUnits }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const colors = CHART_COLORS[useComputedColorScheme('light') === 'dark' ? 'dark' : 'light']
  const [open, setOpen] = useState(false)
  const otherId = useId()
  const leftOutId = useId()

  const base = data.currency ?? ''
  const money = (cents: number | bigint) => formatMoney(cents, base, units(base), locale)
  const number = (n: number) => new Intl.NumberFormat(locale).format(n)
  const { shown, other, otherCents, otherShareE6 } = allocationRows(data)
  const name = (h: Holding) => h.name ?? t('home.allocation.cash')
  const otherName = t('home.allocation.other', {
    count: other.length,
    number: number(other.length),
  })
  const slices = [
    ...shown.map((h, i) => ({ name: name(h), cents: h.cents, color: colors[i] })),
    ...(other.length > 0
      ? [{ name: otherName, cents: Number(otherCents), color: OTHER_COLOR }]
      : []),
  ]
  // Decorative glyphs, not user-facing text.
  const arrow = open ? '\u25BE' : '\u25B8'

  const leftOut = [
    ...(data.securities ?? []).flatMap((s) =>
      s.leftOut
        ? [{ key: s.securityUid ?? '', name: s.securityName ?? '', reason: s.leftOut }]
        : [],
    ),
    ...(data.cash ?? []).flatMap((c) =>
      c.leftOut
        ? [
            {
              key: `cash:${c.currency}`,
              name:
                c.currency === base
                  ? t('home.allocation.cash')
                  : t('home.allocation.cashIn', { currency: c.currency }),
              reason: c.leftOut,
            },
          ]
        : [],
    ),
  ]
  const valued = data.valueOnly?.accounts ?? 0
  const valuedCents = data.valueOnly?.valueCents ?? null

  return (
    <>
      <Group justify="space-between" gap="xs">
        <Text c="dimmed">
          {t('home.allocation.asAt', { date: dateFormatter(locale)(today()) })}
        </Text>
        <Text fw={600}>
          {data.totalCents == null
            ? t('home.allocation.totalUnknown')
            : t('home.allocation.total', { amount: money(data.totalCents) })}
        </Text>
      </Group>
      {slices.length === 0 ? (
        <Text c="dimmed">{t('home.allocation.empty')}</Text>
      ) : (
        <>
          {/* A slice that was not read exactly has no size: the list below still names it. */}
          {slices.every((s) => Number.isFinite(s.cents)) && (
            <Suspense fallback={<Loader aria-label={t('home.investments.loading')} />}>
              <AllocationChart slices={slices} money={money} />
            </Suspense>
          )}
          <Stack component="ul" gap="xs" style={plain} aria-label={t('home.allocation.legend')}>
            {shown.map((h, i) => (
              <li key={h.key}>
                <Line
                  name={name(h)}
                  color={colors[i]}
                  shareE6={h.shareE6}
                  value={money(h.cents)}
                  locale={locale}
                />
              </li>
            ))}
            {other.length > 0 && (
              <li>
                <Line
                  name={otherName}
                  color={OTHER_COLOR}
                  shareE6={otherShareE6}
                  value={money(otherCents)}
                  locale={locale}
                >
                  <ActionIcon
                    variant="subtle"
                    aria-expanded={open}
                    aria-controls={open ? otherId : undefined}
                    aria-label={t(open ? 'home.allocation.hideOther' : 'home.allocation.showOther')}
                    onClick={() => setOpen(!open)}
                  >
                    <span aria-hidden="true">{arrow}</span>
                  </ActionIcon>
                </Line>
                {open && (
                  <Stack component="ul" id={otherId} gap="xs" mt="xs" pl="md" style={plain}>
                    {other.map((h) => (
                      <li key={h.key}>
                        <Line
                          name={name(h)}
                          shareE6={h.shareE6}
                          value={money(h.cents)}
                          locale={locale}
                        />
                      </li>
                    ))}
                  </Stack>
                )}
              </li>
            )}
          </Stack>
        </>
      )}
      {leftOut.length > 0 && (
        <Stack gap={4}>
          <Text id={leftOutId} size="sm" fw={600}>
            {t('home.allocation.leftOut')}
          </Text>
          <Stack component="ul" gap={4} style={plain} aria-labelledby={leftOutId}>
            {leftOut.map((entry) => (
              <Text component="li" size="sm" c="dimmed" key={entry.key}>
                {t('home.allocation.leftOutItem', {
                  name: entry.name,
                  reason: t(`home.allocation.reason.${entry.reason}`),
                })}
              </Text>
            ))}
          </Stack>
        </Stack>
      )}
      {valued > 0 && (
        <Text size="sm" c="dimmed">
          {valuedCents === null
            ? t('home.allocation.valueOnlyUnknown', {
                count: valued,
                number: number(valued),
                currency: base,
              })
            : t('home.allocation.valueOnly', {
                count: valued,
                number: number(valued),
                amount: money(valuedCents),
              })}
        </Text>
      )}
    </>
  )
}

export function AllocationPanel() {
  return (
    <PortfolioFrame>{(data, units) => <Allocation data={data} units={units} />}</PortfolioFrame>
  )
}
