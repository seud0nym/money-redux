import { Alert, List, Loader, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { isNoBaseCurrency, readFailure } from '../api/errors'
import type { ForecastSet } from './forecast'
import type { ForecastView } from './useForecastView'

/** Why there is no forecast yet, or what went wrong getting it. */
export function ForecastStatus({ view }: { view: ForecastView }) {
  const { t } = useTranslation()
  const { choice, accounts, open, chosen, forecast, units } = view
  return (
    <>
      {choice.readFailed && (
        <Alert color="yellow">
          {t(
            choice.uids === null
              ? 'bills.forecast.choiceNotRead'
              : 'bills.forecast.choiceNotRefreshed',
          )}
        </Alert>
      )}
      {choice.saveFailed && <Alert color="yellow">{t('bills.forecast.choiceNotSaved')}</Alert>}
      {accounts.isError && (
        <Alert color="red">{readFailure(t, t('accounts.failed'), accounts.error)}</Alert>
      )}
      {accounts.data && open.length === 0 && <Text c="dimmed">{t('accounts.empty')}</Text>}
      {chosen !== null && chosen.length === 0 && open.length > 0 && (
        <Text c="dimmed">{t('bills.forecast.nonePicked')}</Text>
      )}
      {(accounts.isPending ||
        choice.pending ||
        (forecast.isPending && forecast.fetchStatus !== 'idle') ||
        (forecast.isPlaceholderData && forecast.isFetching) ||
        units.isPending) && <Loader aria-label={t('bills.loading')} />}
      {units.isError && <Alert color="red">{t('bills.failed')}</Alert>}
      {/* With no accounts either, the line above already says why there is nothing. */}
      {isNoBaseCurrency(forecast.error)
        ? open.length > 0 && <Text c="dimmed">{t('errors.NO_BASE_CURRENCY')}</Text>
        : forecast.isError && (
            <Alert color="red">{readFailure(t, t('bills.forecast.failed'), forecast.error)}</Alert>
          )}
    </>
  )
}

/** What the forecast leaves out: accounts from the total, transfers, and unpaid card balances. */
export function ForecastNotices({
  forecast: f,
  names,
}: {
  forecast: ForecastSet
  names: ReadonlyMap<string, string>
}) {
  const { t } = useTranslation()
  const name = (uid?: string) => names.get(uid ?? '') ?? ''
  const omitted = (f.accounts ?? []).filter((a) => !a.inTotal)
  return (
    <>
      {omitted.length > 0 && (
        <List size="sm" c="dimmed" aria-label={t('bills.forecast.omittedAccounts')}>
          {omitted.map((a) => (
            <List.Item key={a.accountUid}>
              {t('bills.forecast.omittedAccount', {
                account: name(a.accountUid),
                currency: a.currency ?? '',
                base: f.currency ?? '',
              })}
            </List.Item>
          ))}
        </List>
      )}
      {(f.accounts ?? [])
        .filter((a) => a.omittedTransfers > 0)
        .map((a) => (
          <Text key={a.accountUid} c="dimmed" size="sm">
            {t('bills.forecast.omitted', {
              count: a.omittedTransfers,
              account: name(a.accountUid),
            })}
          </Text>
        ))}
      {(f.accounts ?? [])
        .filter((a) => a.paymentMissing)
        .map((a) => (
          <Alert key={a.accountUid} color="yellow">
            {t('bills.forecast.paymentMissing', { account: name(a.accountUid) })}
          </Alert>
        ))}
    </>
  )
}
