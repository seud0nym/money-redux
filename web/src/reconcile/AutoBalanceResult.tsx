import { Alert, Button, Stack, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { rowName } from '../register/rowName'
import type { RegisterRow } from '../register/useRegister'
import classes from './Reconcile.module.css'
import type { StatementAutoBalance } from './statement'

/** What auto-balance found: what it ticked, the answers to choose from, or that nothing fits. */
export function AutoBalanceResult({
  result,
  picked,
  rows,
  money,
  locale,
  disabled,
  onPick,
}: {
  result: StatementAutoBalance
  picked: number | undefined
  rows: RegisterRow[]
  money: (cents: number) => string
  locale: string | undefined
  disabled: boolean
  onPick: (index: number) => void
}) {
  const { t } = useTranslation()
  const date = dateFormatter(locale)
  const answers = result.answers ?? []
  const byUid = new Map(rows.map((r) => [r.uid, r]))

  function name(uids: string[]) {
    if (uids.length === 0) return t('reconcile.auto.answerNothing')
    const transactions = uids
      .map((uid) => byUid.get(uid))
      .filter((r) => r !== undefined)
      .map((r) =>
        t('reconcile.auto.transaction', {
          date: date(r.postedOn ?? ''),
          payee: rowName(t, r),
          amount: money(r.amountCents),
        }),
      )
      .join(t('reconcile.auto.separator'))
    return t('reconcile.auto.answer', { transactions })
  }

  function message() {
    if (result.outcome === 'none') {
      return t(result.complete ? 'reconcile.auto.none' : 'reconcile.auto.noneIncomplete')
    }
    if (result.outcome === 'choose') {
      return t(answers.length === 1 ? 'reconcile.auto.chooseOne' : 'reconcile.auto.choose')
    }
    const count = answers[0]?.leftOut?.length ?? 0
    if (count === 0) return t('reconcile.auto.all')
    return t('reconcile.auto.leftOut', {
      count,
      number: new Intl.NumberFormat(locale).format(count),
    })
  }

  return (
    <Alert color={result.outcome === 'ticked' ? 'green' : 'yellow'} role="status">
      <Stack gap="xs">
        <Text size="sm">{message()}</Text>
        {result.outcome === 'choose' &&
          answers.map((a, i) => (
            <Button
              key={i}
              size="xs"
              variant={picked === i ? 'filled' : 'default'}
              aria-pressed={picked === i}
              className={classes.answer}
              disabled={disabled}
              onClick={() => onPick(i)}
            >
              {name(a.leftOut ?? [])}
            </Button>
          ))}
        {result.outcome !== 'none' && !result.complete && (
          <Text size="sm">{t('reconcile.auto.incomplete')}</Text>
        )}
      </Stack>
    </Alert>
  )
}
