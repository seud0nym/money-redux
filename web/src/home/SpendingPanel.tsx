import { ActionIcon, Alert, Box, Group, Loader, Stack, Text, Title } from '@mantine/core'
import { useId, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { isNoBaseCurrency } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount, UNKNOWN_AMOUNT } from '../app/Amount'
import type { MinorUnits } from '../lib/currency'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import { useFormatLocale } from '../settings/FormatSettings'
import { spendingRows, type Category, type SpendingRows } from './spendingRows'
import { useSpending } from './useSpending'

interface Formats {
  currency: string
  units: MinorUnits
  locale?: string
}

/** A category's name, amount and share of the total, as text. */
function Line({
  name,
  cents,
  totalCents,
  formats,
  children,
}: {
  name: string
  cents: number
  totalCents: number
  formats: Formats
  children?: ReactNode
}) {
  // A ratio for display only; no amount is worked out from it.
  const share = Number.isFinite(totalCents)
    ? new Intl.NumberFormat(formats.locale, {
        style: 'percent',
        maximumFractionDigits: 1,
      }).format(cents / totalCents)
    : UNKNOWN_AMOUNT
  return (
    <Group justify="space-between" wrap="nowrap" align="flex-start" gap="sm">
      <Group gap="xs" wrap="nowrap" miw={0}>
        <Text style={{ overflowWrap: 'anywhere' }}>{name}</Text>
        {children}
      </Group>
      <Group gap="sm" wrap="nowrap">
        <Text>
          <Amount cents={cents} {...formats} />
        </Text>
        <Text c="dimmed" w="4.5em" ta="right">
          {share}
        </Text>
      </Group>
    </Group>
  )
}

/** Decoration only: the line above it says the same in words. */
function Bar({ cents, largestCents }: { cents: number; largestCents: number }) {
  // The largest itself may not have been read exactly, and has no ratio then.
  const ratio = cents === largestCents ? 1 : cents / largestCents
  return (
    <Box
      aria-hidden="true"
      data-testid="bar"
      h={8}
      bg="blue"
      style={{ width: `${ratio * 100}%`, borderRadius: 4 }}
    />
  )
}

const plain = { listStyle: 'none', margin: 0, padding: 0 } as const

function Bars({ rows, formats }: { rows: SpendingRows; formats: Formats }) {
  const { t } = useTranslation()
  const [open, setOpen] = useState(false)
  const otherId = useId()
  const { shown, other, otherCents, totalCents, largestCents } = rows
  const name = (c: Category) => c.name ?? t('home.spending.uncategorised')
  // Decorative glyphs, not user-facing text.
  const arrow = open ? '\u25BE' : '\u25B8'
  const number = new Intl.NumberFormat(formats.locale).format(other.length)

  return (
    <Stack component="ul" gap="xs" style={plain} aria-label={t('home.spending.title')}>
      {shown.map((c) => (
        <li key={c.uid ?? ''}>
          <Line
            name={name(c)}
            cents={c.spentCents ?? 0}
            totalCents={totalCents}
            formats={formats}
          />
          <Bar cents={c.spentCents ?? 0} largestCents={largestCents} />
        </li>
      ))}
      {other.length > 0 && (
        <li>
          <Line
            name={t('home.spending.other', { count: other.length, number })}
            cents={otherCents}
            totalCents={totalCents}
            formats={formats}
          >
            <ActionIcon
              variant="subtle"
              size="sm"
              aria-expanded={open}
              aria-controls={open ? otherId : undefined}
              aria-label={t(open ? 'home.spending.hideOther' : 'home.spending.showOther')}
              onClick={() => setOpen(!open)}
            >
              <span aria-hidden="true">{arrow}</span>
            </ActionIcon>
          </Line>
          <Bar cents={otherCents} largestCents={largestCents} />
          {open && (
            <Stack
              component="ul"
              id={otherId}
              gap={4}
              mt="xs"
              style={{ ...plain, paddingLeft: 16 }}
            >
              {other.map((c) => (
                <li key={c.uid}>
                  <Line
                    name={name(c)}
                    cents={c.spentCents ?? 0}
                    totalCents={totalCents}
                    formats={formats}
                  />
                </li>
              ))}
            </Stack>
          )}
        </li>
      )}
    </Stack>
  )
}

function Refunds({ refunds, formats }: { refunds: Category[]; formats: Formats }) {
  const { t } = useTranslation()
  const headingId = useId()
  return (
    <Stack gap={4}>
      <Title order={3} size="h5" id={headingId}>
        {t('home.spending.refunds')}
      </Title>
      <Stack component="ul" gap={4} style={plain} aria-labelledby={headingId}>
        {refunds.map((c) => (
          <Group component="li" key={c.uid ?? ''} justify="space-between" wrap="nowrap" gap="sm">
            <Text style={{ overflowWrap: 'anywhere' }}>
              {c.name ?? t('home.spending.uncategorised')}
            </Text>
            <Text>
              <Amount cents={-(c.spentCents ?? 0)} {...formats} />
            </Text>
          </Group>
        ))}
      </Stack>
    </Stack>
  )
}

export function SpendingPanel() {
  const { t } = useTranslation()
  const spending = useSpending()
  const units = useMinorUnits()
  const locale = useFormatLocale()

  if (spending.isPending || units.isPending) {
    return <Loader aria-label={t('home.spending.loading')} />
  }
  if (isNoBaseCurrency(spending.error) && !units.isError) {
    return <Text c="dimmed">{t('errors.NO_BASE_CURRENCY')}</Text>
  }
  if (spending.isError || units.isError) {
    return <Alert color="red">{t('home.spending.failed')}</Alert>
  }

  const { data } = spending
  const formats: Formats = { currency: data.currency ?? '', units: units.data, locale }
  const rows = spendingRows(data.categories ?? [])
  const date = dateFormatter(locale)
  const omitted = data.omittedAccounts ?? 0
  return (
    <>
      <Group justify="space-between" gap="xs">
        <Text c="dimmed">
          {t('home.spending.period', {
            from: date(data.fromOn ?? ''),
            to: date(data.toOn ?? ''),
          })}
        </Text>
        <Text fw={600}>
          {t('home.spending.total', {
            amount: formatMoney(
              rows.totalCents,
              formats.currency,
              formats.units(formats.currency),
              locale,
            ),
          })}
        </Text>
      </Group>
      {rows.totalCents === 0 ? (
        <Text c="dimmed">{t('home.spending.empty')}</Text>
      ) : (
        <Bars rows={rows} formats={formats} />
      )}
      {rows.refunds.length > 0 && <Refunds refunds={rows.refunds} formats={formats} />}
      {omitted > 0 && (
        <Text size="sm" c="dimmed">
          {t('home.spending.omitted', {
            count: omitted,
            number: new Intl.NumberFormat(locale).format(omitted),
          })}
        </Text>
      )}
    </>
  )
}
