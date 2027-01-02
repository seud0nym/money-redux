import {
  Alert,
  Button,
  Checkbox,
  Group,
  Loader,
  NativeSelect,
  Paper,
  Stack,
  Text,
  Textarea,
  TextInput,
  Title,
} from '@mantine/core'
import { useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useNavigate, useParams } from 'react-router-dom'
import { useUnsavedDraft } from '../app/unsaved'
import { ApiError, apiError, errorText, readFailure } from '../api/errors'
import { useCurrencyCodes, useMinorUnits } from '../api/useCurrencies'
import { today } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'
import {
  DEFAULT_GROUP,
  KINDS,
  PAYMENT_RULES,
  draftFromAccount,
  newDraft,
  sectionsFor,
  toInput,
} from './accountDraft'
import type { AccountDetail, AccountDraft } from './accountDraft'
import { FullAccountNumber } from './FullAccountNumber'
import { useAccount, useAccounts, useSaveAccount } from './useAccounts'

/** The API field names an input feeds (`creditLimit` is sent as `creditLimitCents`). */
function fieldKeys(key: string): string[] {
  const sent: Record<string, string> = {
    creditLimit: 'creditLimitCents',
    minimumPayment: 'minimumPaymentCents',
    annualRate: 'annualRateE6',
  }
  return [key, sent[key] ?? key]
}

/** The account screen: `/accounts/new` creates, `/accounts/:uid/edit` edits, closes and reopens. */
export function AccountScreen() {
  const { uid } = useParams()
  // Another account starts a new edit session.
  return <AccountSession key={uid ?? 'new'} uid={uid} />
}

function AccountSession({ uid }: { uid?: string }) {
  const { t } = useTranslation()
  const account = useAccount(uid ?? '', { enabled: uid !== undefined })
  const units = useMinorUnits()
  const codes = useCurrencyCodes()
  const list = useAccounts()
  const locale = useFormatLocale()
  // The account as the edit session read it. A background refresh (such as after a reconnect) must
  // not replace what the user is typing, and a save sends the version read here: only an explicit
  // Reload takes a newer one.
  const [snapshot, setSnapshot] = useState<AccountDetail>()
  const [reloads, setReloads] = useState(0)
  if (uid && account.data && !snapshot) setSnapshot(account.data)

  // An error shows only when there is nothing to show instead: a failed background read keeps the form.
  const failed = (q: { isError: boolean; data?: unknown }) => q.isError && q.data === undefined
  if (failed(units) || failed(codes) || failed(list) || (uid && !snapshot && account.isError)) {
    return (
      <Alert color="red">
        {readFailure(t, t('accounts.form.loadFailed'), list.error, account.error)}
      </Alert>
    )
  }
  if (!units.data || !codes.data || !list.data || (uid && !snapshot)) {
    return <Loader aria-label={t('accounts.form.loading')} />
  }
  const base = codes.data.includes('USD') ? 'USD' : (codes.data[0] ?? '')
  const draft = snapshot
    ? draftFromAccount(snapshot, units.data(snapshot.currency ?? ''), locale)
    : newDraft(today(), base)
  // A failed background read keeps the form and says so, without blocking it.
  const refreshFailed = [units, codes, list, account].some((q) => q.isError)
  return (
    <>
      {refreshFailed && (
        <Alert color="yellow" mb="sm">
          {t('accounts.form.refreshFailed')}
        </Alert>
      )}
      <AccountForm
        key={`${snapshot?.version}:${reloads}`}
        account={snapshot}
        initial={draft}
        currencies={codes.data}
        groups={list.data.groups ?? []}
        accounts={list.data.accounts ?? []}
        digits={(currency) => units.data(currency)}
        locale={locale}
        onReload={() =>
          void account.refetch().then((r) => {
            if (!r.data) return
            setSnapshot(r.data)
            setReloads((n) => n + 1)
          })
        }
      />
    </>
  )
}

interface Props {
  account?: AccountDetail
  initial: AccountDraft
  currencies: string[]
  groups: { uid?: string; name?: string }[]
  accounts: { uid?: string; name?: string; kind?: string }[]
  digits: (currency: string) => number
  locale?: string
  onReload: () => void
}

function AccountForm({
  account,
  initial,
  currencies,
  groups,
  accounts,
  digits,
  locale,
  onReload,
}: Props) {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const save = useSaveAccount()
  const [draft, setDraft] = useState(initial)
  useUnsavedDraft(draft)
  const [error, setError] = useState<unknown>()
  const editing = account !== undefined
  const s = sectionsFor(draft.kind)
  const bad = error instanceof ApiError ? error.params.field : undefined
  // `creditLimitCents` and `creditLimit` name the same input.
  const has = (...fields: string[]) => bad !== undefined && fields.includes(bad)

  const set = <K extends keyof AccountDraft>(key: K, value: AccountDraft[K]) => {
    setDraft((d) => ({ ...d, [key]: value }))
    // A field's own error ends when it changes; others, and STALE, stay until their recovery.
    setError((e: unknown) =>
      e instanceof ApiError && e.params.field && fieldKeys(key).includes(e.params.field)
        ? undefined
        : e,
    )
  }

  function submit(next: AccountDraft) {
    if (save.isPending) return
    let input
    try {
      input = toInput(next, digits(next.currencyCode), locale)
    } catch (err) {
      setError(err)
      return
    }
    setError(undefined)
    save.mutate(
      { uid: account?.uid, version: account?.version, input },
      {
        onSuccess: () => void navigate('/accounts'),
        onError: (err) => setError(err),
      },
    )
  }

  function onSubmit(e: FormEvent) {
    e.preventDefault()
    submit(draft)
  }

  const stale = error instanceof ApiError && error.code === 'STALE'
  const title = editing ? t('accounts.form.editTitle') : t('accounts.form.newTitle')
  const text = (
    field: keyof AccountDraft & string,
    label: string,
    flag: string[],
    extra: { inputMode?: 'decimal'; type?: string; description?: string } = {},
  ) => (
    <TextInput
      label={label}
      value={draft[field] as string}
      error={has(...flag)}
      onChange={(e) => set(field, e.currentTarget.value as never)}
      {...extra}
    />
  )

  return (
    <Paper withBorder p="md" maw={640}>
      <form aria-label={title} onSubmit={onSubmit} noValidate>
        <Stack>
          <Title order={1}>{title}</Title>
          <TextInput
            label={t('errors.field.name')}
            value={draft.name}
            error={has('name')}
            onChange={(e) => set('name', e.currentTarget.value)}
          />
          {editing ? (
            <TextInput
              label={t('errors.field.kind')}
              value={t(`accounts.form.kindName.${draft.kind}`, { defaultValue: draft.kind })}
              readOnly
            />
          ) : (
            <NativeSelect
              label={t('errors.field.kind')}
              value={draft.kind}
              error={has('kind')}
              onChange={(e) => {
                const kind = e.currentTarget.value
                // The kind's default; a hidden choice is never carried over from another kind.
                setDraft((d) => ({ ...d, kind, includeInForecast: sectionsFor(kind).forecast }))
              }}
              data={KINDS.map((k) => ({ value: k, label: t(`accounts.form.kindName.${k}`) }))}
            />
          )}
          <NativeSelect
            label={t('errors.field.currencyCode')}
            value={draft.currencyCode}
            error={has('currencyCode')}
            disabled={account?.currencyLocked}
            description={account?.currencyLocked ? t('accounts.form.currencyLocked') : undefined}
            onChange={(e) => set('currencyCode', e.currentTarget.value)}
            data={[...new Set([draft.currencyCode, ...currencies])].filter((c) => c)}
          />
          <NativeSelect
            label={t('errors.field.groupUid')}
            value={draft.groupUid}
            error={has('groupUid')}
            onChange={(e) => set('groupUid', e.currentTarget.value)}
            data={[
              ...(editing
                ? [{ value: '', label: t('accounts.form.noGroup') }]
                : [
                    { value: DEFAULT_GROUP, label: t('accounts.form.defaultGroup') },
                    { value: '', label: t('accounts.form.noGroup') },
                  ]),
              ...groups.map((g) => ({ value: g.uid ?? '', label: g.name ?? '' })),
            ]}
          />
          {text('openedOn', t('errors.field.openedOn'), ['openedOn'], { type: 'date' })}
          {text('closedOn', t('errors.field.closedOn'), ['closedOn'], { type: 'date' })}
          {text(
            'accountNumberLast4',
            t('errors.field.accountNumberLast4'),
            ['accountNumberLast4'],
            account?.fullNumberKept ? { description: t('accounts.form.last4Hint') } : {},
          )}
          {account?.uid && account.fullNumberKept && <FullAccountNumber uid={account.uid} />}
          {s.related && (
            <NativeSelect
              label={t('errors.field.relatedAccountUid')}
              description={t('accounts.form.relatedHint')}
              value={draft.relatedAccountUid}
              error={has('relatedAccountUid')}
              onChange={(e) => set('relatedAccountUid', e.currentTarget.value)}
              data={[
                { value: '', label: t('accounts.form.noRelated') },
                ...accounts
                  .filter((a) => a.kind !== 'investment' && a.uid !== account?.uid)
                  .map((a) => ({ value: a.uid ?? '', label: a.name ?? '' })),
              ]}
            />
          )}
          {s.card && (
            <fieldset aria-label={t('accounts.form.cardSection')} style={{ border: 0, padding: 0 }}>
              <Stack>
                {text('creditLimit', t('errors.field.creditLimitCents'), ['creditLimitCents'], {
                  inputMode: 'decimal',
                })}
                {text(
                  'minimumPayment',
                  t('errors.field.minimumPaymentCents'),
                  ['minimumPaymentCents'],
                  { inputMode: 'decimal' },
                )}
                {text('statementDay', t('errors.field.statementDay'), ['statementDay'], {
                  description: t('accounts.form.dayHint'),
                })}
                {text('paymentDueDay', t('errors.field.paymentDueDay'), ['paymentDueDay'], {
                  description: t('accounts.form.dayHint'),
                })}
                <NativeSelect
                  label={t('errors.field.paymentRule')}
                  description={t('accounts.form.paymentRuleHint')}
                  value={draft.paymentRule}
                  error={has('paymentRule')}
                  onChange={(e) => set('paymentRule', e.currentTarget.value)}
                  data={PAYMENT_RULES.map((r) => ({
                    value: r,
                    label: t(`accounts.form.paymentRuleName.${r || 'bill'}`),
                  }))}
                />
              </Stack>
            </fieldset>
          )}
          {s.rate &&
            text('annualRate', t('errors.field.annualRateE6'), ['annualRateE6'], {
              inputMode: 'decimal',
            })}
          <Checkbox
            label={t('errors.field.favourite')}
            checked={draft.favourite}
            onChange={(e) => set('favourite', e.currentTarget.checked)}
          />
          {
            <Checkbox
              label={t('errors.field.includeInForecast')}
              checked={draft.includeInForecast}
              onChange={(e) => set('includeInForecast', e.currentTarget.checked)}
            />
          }
          <Textarea
            label={t('errors.field.notes')}
            value={draft.notes}
            error={has('notes')}
            onChange={(e) => set('notes', e.currentTarget.value)}
          />
          {error !== undefined && (
            <Alert color="red">
              <Group justify="space-between">
                <Text size="sm">
                  {stale
                    ? t('accounts.form.stale')
                    : errorText(t, error instanceof ApiError ? error : apiError(undefined))}
                </Text>
                {stale && (
                  <Button size="xs" variant="default" onClick={onReload}>
                    {t('accounts.form.reload')}
                  </Button>
                )}
              </Group>
            </Alert>
          )}
          <Group justify="space-between">
            <div>
              {editing && !draft.closedOn && (
                <Button variant="default" onClick={() => submit({ ...draft, closedOn: today() })}>
                  {t('accounts.form.close')}
                </Button>
              )}
              {editing && draft.closedOn && (
                <Button variant="default" onClick={() => submit({ ...draft, closedOn: '' })}>
                  {t('accounts.form.reopen')}
                </Button>
              )}
            </div>
            <Group gap="xs">
              {save.isPending && <Loader size="xs" aria-label={t('accounts.form.saving')} />}
              <Button variant="default" onClick={() => void navigate(-1)}>
                {t('accounts.form.cancel')}
              </Button>
              <Button type="submit">{t('accounts.form.save')}</Button>
            </Group>
          </Group>
        </Stack>
      </form>
    </Paper>
  )
}
