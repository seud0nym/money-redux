import { Alert, Anchor, Button, Group, Loader, Stack, Text, Title } from '@mantine/core'
import { useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { ApiError } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import type { EntryContext } from '../register/draft'
import type { AccountSummary } from '../register/pickers'
import { useFormatLocale } from '../settings/FormatSettings'
import { DetailsForm } from './DetailsForm'
import { statementError } from './errors'
import { History } from './History'
import { PayCard } from './PayCard'
import classes from './Reconcile.module.css'
import { RemoveStatement } from './RemoveStatement'
import { canReconcile, isCard } from './statement'
import type { StatementSummary } from './statement'
import { Ticking } from './Ticking'
import { useStatement, useStatementList } from './useStatements'

/**
 * Reconciles one account against a statement: its details, then ticking off (docs/schema-design.md,
 * D22).
 */
export function ReconcilePage() {
  const { uid = '' } = useParams()
  // Keyed by account, so that nothing of one account's statement is carried into another's.
  return <Reconcile key={uid} uid={uid} />
}

function Reconcile({ uid }: { uid: string }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const navigate = useNavigate()
  const account = useAccount(uid)
  const accounts = useAccounts()
  const units = useMinorUnits()
  const list = useStatementList(uid)
  const unfinishedUid = list.data?.unfinishedUid
  const statement = useStatement(unfinishedUid)

  const [ticking, setTicking] = useState(false)
  // The statement just finished, until another is started or it is undone.
  const [finished, setFinished] = useState<string>()
  // Counts the forms started, so each starts afresh.
  const [forms, setForms] = useState(0)

  const accountList = useMemo(() => accounts.data?.accounts ?? [], [accounts.data])
  const summary = accountList.find((a) => a.uid === uid)
  const currency = list.data?.currency
  const minorUnits = units.data
  const ctx = useMemo<EntryContext | undefined>(() => {
    if (!currency || !minorUnits) return undefined
    const names = new Map(accountList.map((a) => [a.uid, a]))
    return {
      accountUid: uid,
      currency,
      locale,
      minorUnits,
      currencyOf: (other) => names.get(other)?.currency,
      transferLabel: (other) =>
        t('register.entry.transferOption', { account: names.get(other)?.name ?? '' }),
      pathSeparator: t('register.pathSeparator'),
    }
  }, [uid, currency, minorUnits, locale, accountList, t])

  // Another window may have undone it, or a change may have made it unfinished again.
  const stillFinished = list.data?.statements?.some(
    (s) => s.uid === finished && s.status === 'done',
  )
  const register = `/accounts/${uid}`
  // A statement discarded elsewhere is gone before the list says so: that is no failure.
  const gone = statement.error instanceof ApiError && statement.error.code === 'NOT_FOUND'
  const failed =
    account.isError ||
    accounts.isError ||
    units.isError ||
    list.isError ||
    (statement.isError && !gone)
  // An unfinished statement must be read before the first screen can be filled in.
  const loaded = account.data && summary && ctx && list.data && (!unfinishedUid || statement.data)
  const detail = unfinishedUid ? statement.data : undefined

  function retry() {
    return Promise.all([
      account.refetch(),
      accounts.refetch(),
      units.refetch(),
      list.refetch(),
      unfinishedUid ? statement.refetch() : undefined,
    ])
  }

  /** Back to the first screen, started afresh. */
  function startAgain() {
    setTicking(false)
    setForms((n) => n + 1)
  }

  return (
    <Stack className={classes.page}>
      <Group justify="space-between">
        <Title order={1}>{t('reconcile.title', { account: account.data?.name ?? '' })}</Title>
        <Anchor component={Link} to={register}>
          {t('reconcile.back')}
        </Anchor>
      </Group>
      {failed && (
        <Alert color="red">
          <Group justify="space-between">
            <Text size="sm">
              {statementError(t, list.error ?? account.error ?? accounts.error ?? statement.error)}
            </Text>
            <Button size="xs" variant="default" onClick={() => void retry()}>
              {t('register.retry')}
            </Button>
          </Group>
        </Alert>
      )}
      {!loaded && !failed && <Loader aria-label={t('reconcile.loading')} />}
      {loaded && !canReconcile(summary) && <Alert>{t('errors.ACCOUNT_NOT_RECONCILABLE')}</Alert>}
      {loaded && canReconcile(summary) && (
        <>
          {stillFinished && !ticking && <Alert color="green">{t('reconcile.finished')}</Alert>}
          {finished && stillFinished && !ticking && isCard(account.data.kind) && (
            <PayCard key={finished} statementUid={finished} accounts={accountList} ctx={ctx} />
          )}
          {ticking && detail && detail.statement?.status === 'open' ? (
            <Ticking
              accountUid={uid}
              kind={account.data.kind}
              detail={detail}
              ctx={ctx}
              accounts={accountList}
              onDetails={startAgain}
              onPostpone={() => void navigate(register)}
              onFinished={(finishedUid) => {
                setFinished(finishedUid)
                startAgain()
              }}
              onDiscarded={startAgain}
            />
          ) : (
            <>
              <DetailsForm
                key={`${unfinishedUid ?? 'new'}-${forms}`}
                accountUid={uid}
                kind={account.data.kind}
                list={list.data}
                detail={detail}
                ctx={ctx}
                onSaved={() => {
                  setFinished(undefined)
                  setTicking(true)
                }}
                // The form is made once, so only after the fresh read has arrived.
                onReload={() => void retry().then(() => setForms((n) => n + 1))}
              />
              {detail?.statement && (
                <Discard
                  statement={detail.statement}
                  accountUid={uid}
                  accounts={accountList}
                  onDiscarded={startAgain}
                />
              )}
              <History
                list={list.data}
                card={isCard(account.data.kind)}
                ctx={ctx}
                accounts={accountList}
                onUndone={() => {
                  setFinished(undefined)
                  startAgain()
                }}
              />
            </>
          )}
        </>
      )}
    </Stack>
  )
}

/** Discards the unfinished statement from the first screen, after asking. */
function Discard({
  onDiscarded,
  ...props
}: {
  statement: StatementSummary
  accountUid: string
  accounts: AccountSummary[]
  onDiscarded: () => void
}) {
  const { t } = useTranslation()
  const [asking, setAsking] = useState(false)
  return (
    <Group>
      <Button variant="default" color="red" onClick={() => setAsking(true)}>
        {t('reconcile.discard.button')}
      </Button>
      {asking && (
        <RemoveStatement
          {...props}
          onClose={() => setAsking(false)}
          onRemoved={() => {
            setAsking(false)
            onDiscarded()
          }}
        />
      )}
    </Group>
  )
}
