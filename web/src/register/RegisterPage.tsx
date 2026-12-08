import { Alert, Button, Group, Loader, Stack, Text, TextInput, Title } from '@mantine/core'
import { useCallback, useDeferredValue, useMemo, useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useParams } from 'react-router-dom'
import { useAccount } from '../accounts/useAccounts'
import { intlLocale } from '../lib/money'
import { matchesText } from './filter'
import { RegisterGrid } from './RegisterGrid'
import { useRegister } from './useRegister'
import type { Jump, Range } from './useRegister'

/** One account's register: read-only, opening at the newest rows. */
export function RegisterPage() {
  const { uid = '' } = useParams()
  const { t, i18n } = useTranslation()
  const locale = intlLocale(i18n.language)
  const account = useAccount(uid)

  const [range, setRange] = useState<Range>({})
  const [jump, setJump] = useState<Jump>()
  const [jumpDate, setJumpDate] = useState('')
  const [text, setText] = useState('')
  const needle = useDeferredValue(text.trim().toLocaleLowerCase(locale))

  const register = useRegister(uid, range, jump)
  const { fetchPreviousPage, fetchNextPage } = register
  const pages = register.data?.pages
  const rows = useMemo(
    () => (pages ?? []).flatMap((p) => p.rows ?? []).filter((r) => matchesText(r, needle, locale)),
    [pages, needle, locale],
  )
  // A call while a read is under way is ignored rather than restarting it, so a fast scroll that
  // asks twice reads once.
  const loadPrevious = useCallback(
    () => void fetchPreviousPage({ cancelRefetch: false }),
    [fetchPreviousPage],
  )
  const loadNext = useCallback(() => void fetchNextPage({ cancelRefetch: false }), [fetchNextPage])

  function setEnd(end: keyof Range, value: string) {
    setRange((r) => ({ ...r, [end]: value || undefined }))
    setJump(undefined)
  }

  function onJump(e: FormEvent) {
    e.preventDefault()
    if (jumpDate) setJump((j) => ({ date: jumpDate, seq: (j?.seq ?? 0) + 1 }))
  }

  const more = register.hasPreviousPage || register.hasNextPage
  const empty = pages !== undefined && rows.length === 0 && !more && !register.isFetching

  return (
    <Stack>
      <Title order={1}>{account.data?.name ?? t('register.title')}</Title>
      <Group align="end" wrap="wrap">
        <TextInput
          label={t('register.filter')}
          value={text}
          onChange={(e) => setText(e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.from')}
          value={range.from ?? ''}
          onChange={(e) => setEnd('from', e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.to')}
          value={range.to ?? ''}
          onChange={(e) => setEnd('to', e.currentTarget.value)}
        />
        <Group component="form" align="end" gap="xs" onSubmit={onJump}>
          <TextInput
            type="date"
            label={t('register.jumpTo')}
            value={jumpDate}
            onChange={(e) => setJumpDate(e.currentTarget.value)}
          />
          <Button type="submit" variant="default">
            {t('register.jump')}
          </Button>
        </Group>
        {(register.isFetchingPreviousPage || register.isFetchingNextPage) && (
          <Loader size="sm" aria-label={t('register.loadingMore')} />
        )}
      </Group>
      {register.isError && <Alert color="red">{t('register.failed')}</Alert>}
      {register.isPending && <Loader aria-label={t('register.loading')} />}
      {pages && (
        <>
          <RegisterGrid
            // A new read lands afresh.
            key={JSON.stringify([range, jump?.seq])}
            rows={rows}
            currency={pages?.[0]?.currency ?? ''}
            locale={locale}
            landing={pages?.[0]?.landing ?? 'end'}
            // After a failed read that way, stop: reading again at once would only fail again.
            hasPrevious={register.hasPreviousPage && !register.isFetchPreviousPageError}
            hasNext={register.hasNextPage && !register.isFetchNextPageError}
            loading={register.isFetching}
            loadPrevious={loadPrevious}
            loadNext={loadNext}
          />
          {empty && (
            <Text c="dimmed">{needle ? t('register.noMatches') : t('register.empty')}</Text>
          )}
        </>
      )}
    </Stack>
  )
}
