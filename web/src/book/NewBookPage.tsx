import { Alert, Button, Group, Loader, Stack, Text, Title } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { ImportPage } from '../importer/ImportPage'
import { NewBookFields, useNewBookDraft } from '../importer/NewBookFields'
import { useImportInfo } from '../importer/useImport'
import { useNewBook, useSetUpNewBook } from './useBook'

/**
 * The last step of setup without an import (docs/schema-design.md D18.9): the open book's name and
 * base currency, with which it gets its starter data. Shown for as long as the book has none, so a
 * book left at this step, or made before there was one, is asked for them when it is next opened.
 *
 * The book can be filled from a Money file here instead, but no longer once it has its starter data.
 * An import that is running, or has just failed, is shown whichever window started it.
 */
export function NewBookPage({
  onImportStarted,
}: {
  onImportStarted?: (claimToken: string | null) => void
}) {
  const { t } = useTranslation()
  const run = useImportInfo().data?.status?.state
  // Undefined until the user chooses: then the server's import decides.
  const [importing, setImporting] = useState<boolean | undefined>(undefined)
  if (run === 'RUNNING' || (importing ?? run === 'FAILED')) {
    return <ImportPage onStarted={onImportStarted} onBack={() => setImporting(false)} />
  }
  return (
    <Stack gap="md" maw={560}>
      <Title order={1}>{t('book.new.title')}</Title>
      <Text>{t('book.new.intro')}</Text>
      <Stack gap="xs">
        <Text>{t('book.new.importIntro')}</Text>
        <Button variant="default" w="fit-content" onClick={() => setImporting(true)}>
          {t('book.setup.import')}
        </Button>
      </Stack>
      <NewBookForm />
    </Stack>
  )
}

function NewBookForm() {
  const { t } = useTranslation()
  const info = useNewBook()
  const save = useSetUpNewBook()
  const draft = useNewBookDraft(info.data?.defaultBaseCurrency)

  if (info.isPending) return <Loader aria-label={t('book.loading')} />
  if (info.isError) {
    return (
      <Alert color="red" role="alert">
        <Group gap="sm">
          <Text>{errorText(t, info.error)}</Text>
          <Button variant="subtle" size="compact-sm" onClick={() => void info.refetch()}>
            {t('book.retry')}
          </Button>
        </Group>
      </Alert>
    )
  }
  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (draft.chosen && !save.isPending) save.mutate(draft.chosen)
  }
  return (
    <form onSubmit={submit} noValidate autoComplete="off">
      <Stack gap="md">
        <NewBookFields
          draft={draft}
          currencies={info.data.baseCurrencies ?? []}
          disabled={save.isPending}
        />
        {save.error && (
          <Alert color="red" role="alert">
            {errorText(t, save.error)}
          </Alert>
        )}
        <Button type="submit" w="fit-content" loading={save.isPending} disabled={!draft.chosen}>
          {t('book.setup.finish')}
        </Button>
      </Stack>
    </form>
  )
}
