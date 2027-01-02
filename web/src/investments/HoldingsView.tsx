import { Alert, Anchor, Loader, Table, Text } from '@mantine/core'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'
import { readFailure } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount, UNKNOWN_AMOUNT } from '../app/Amount'
import { ExplainedHeading } from '../app/ExplainedHeading'
import classes from '../app/listTable.module.css'
import { formatDate } from '../lib/date'
import { formatPercentE6, formatScaled } from '../lib/scaled'
import { useFormatLocale } from '../settings/FormatSettings'
import { CostMethodBadge } from './CostMethodBadge'
import own from './HoldingsView.module.css'
import { useInvestments } from './useInvestments'

/** What an investment account holds now, its cash, and what they come to. */
export function HoldingsView({ uid }: { uid: string }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const { data, error, isPending, isError } = useInvestments()
  const units = useMinorUnits()
  if (isPending || units.isPending) return <Loader aria-label={t('investments.loading')} />
  const account = data?.find((a) => a.uid === uid)
  if (isError || units.isError || !account) {
    return <Alert color="red">{readFailure(t, t('investments.failed'), error)}</Alert>
  }

  const money = (cents: number | null | undefined, currency = account.currency) => (
    <Amount cents={cents ?? null} currency={currency} units={units.data} locale={locale} />
  )
  const heading = (label: string) => (
    <Table.Th ta="right" className={classes.wide}>
      {label}
    </Table.Th>
  )
  const figure = (value: ReactNode) => (
    <Table.Td ta="right" className={classes.amount}>
      {value}
    </Table.Td>
  )
  /** A line of cash, with its amount under the market values. */
  const cash = (key: string, label: ReactNode, amount: ReactNode) => (
    <Table.Tr key={key} data-testid="holdings-cash">
      <Table.Td className={own.first}>{label}</Table.Td>
      <Table.Td colSpan={5} />
      {figure(amount)}
      <Table.Td colSpan={4} />
    </Table.Tr>
  )
  const percent = (ratioE6: number | null | undefined) =>
    ratioE6 == null ? (
      UNKNOWN_AMOUNT
    ) : (
      <Text span inherit c={ratioE6 < 0 ? 'red' : undefined}>
        {formatPercentE6(ratioE6, locale, 2)}
      </Text>
    )
  const total = (value: ReactNode) => (
    <Table.Th ta="right" className={classes.amount}>
      {value}
    </Table.Th>
  )
  const held = account.holdings.filter((h) => h.quantityE8 !== '0')
  const unknown = held.filter((h) => h.unrealisedGainCents == null)

  return (
    <>
      {held.length === 0 && <Text c="dimmed">{t('investments.held.empty')}</Text>}
      <Table.ScrollContainer minWidth={1000} type="native">
        <Table aria-label={t('investments.views.holdings')}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th className={`${classes.nameHeading} ${own.first}`}>
                {t('investments.held.name')}
              </Table.Th>
              <Table.Th>{t('investments.held.symbol')}</Table.Th>
              {heading(t('investments.held.lastTransaction'))}
              {heading(t('investments.held.lastPrice'))}
              {heading(t('investments.quantity'))}
              {heading(t('investments.costBasis'))}
              {heading(t('investments.marketValue'))}
              <ExplainedHeading
                label={t('investments.held.gain')}
                hint={t('investments.held.gainHint')}
              />
              <ExplainedHeading
                label={t('investments.held.gainPercent')}
                hint={t('investments.held.gainPercentHint')}
              />
              <ExplainedHeading
                label={t('investments.held.income')}
                hint={t('investments.held.incomeHint')}
              />
              <ExplainedHeading
                label={t('investments.held.share')}
                hint={t('investments.held.shareHint')}
              />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {held.map((h) => (
              <Table.Tr key={h.securityUid}>
                <Table.Td className={own.first}>
                  {h.securityName}
                  <CostMethodBadge method={h.costMethod} />
                </Table.Td>
                <Table.Td className={classes.amount}>{h.symbol}</Table.Td>
                {figure(h.lastTransactionOn && formatDate(h.lastTransactionOn, locale))}
                {figure(
                  h.priceE10 == null ? UNKNOWN_AMOUNT : formatScaled(h.priceE10, 10, locale, 2, 10),
                )}
                {figure(formatScaled(h.quantityE8, 8, locale))}
                {figure(money(h.costBasisCents))}
                {figure(money(h.marketValueCents, h.currency))}
                {figure(money(h.unrealisedGainCents))}
                {figure(percent(h.gainE6))}
                {figure(money(h.incomeCents))}
                {figure(percent(h.shareE6))}
              </Table.Tr>
            ))}
            {account.linkedCash.map((l) =>
              cash(
                l.accountUid,
                <>
                  <Anchor
                    component={Link}
                    to={`/accounts/${uid}/cash/${l.accountUid}`}
                    inherit
                    c={l.closed ? 'dimmed' : undefined}
                  >
                    {l.name}
                  </Anchor>
                  {l.closed && (
                    <Text span inherit c="dimmed" ml="xs">
                      {t('accounts.closedTag')}
                    </Text>
                  )}
                </>,
                money(l.balanceCents, l.currency),
              ),
            )}
            {(account.cashCents !== 0 || account.linkedCash.length === 0) &&
              cash('own', t('investments.ownCash'), money(account.cashCents))}
            <Table.Tr data-testid="holdings-total">
              <Table.Th scope="row" className={own.first}>
                {t('accounts.total')}
              </Table.Th>
              <Table.Td colSpan={4} />
              {total(money(account.heldTotal?.costBasisCents))}
              {total(money(account.valueCents))}
              {total(money(account.heldTotal?.unrealisedGainCents))}
              {total(percent(account.heldTotal?.gainE6))}
              {total(money(account.heldTotal?.incomeCents))}
              <Table.Td />
            </Table.Tr>
          </Table.Tbody>
        </Table>
      </Table.ScrollContainer>
      {unknown.length > 0 && unknown.length < held.length && (
        <Text size="sm" c="dimmed">
          {t('investments.held.totalLeavesOut', {
            names: new Intl.ListFormat(locale).format(unknown.map((h) => h.securityName)),
          })}
        </Text>
      )}
    </>
  )
}
