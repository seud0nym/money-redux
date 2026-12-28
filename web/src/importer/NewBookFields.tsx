import { Select, TextInput } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'

/** The longest book name the server takes, in characters. */
const MAX_BOOK_NAME = 100

/**
 * What is typed for a new book's base currency and name. Until the user picks a currency, the
 * server's default (from their locale) applies; until they type a name, a generic one does.
 */
export function useNewBookDraft(defaultCurrency: string | null | undefined) {
  const { t } = useTranslation()
  const [baseCurrency, setBaseCurrency] = useState<string | null | undefined>(undefined)
  const [typedName, setName] = useState<string | undefined>(undefined)
  const currency = baseCurrency === undefined ? (defaultCurrency ?? null) : baseCurrency
  const name = typedName ?? t('import.newBook.defaultName')
  return {
    currency,
    name,
    setCurrency: setBaseCurrency,
    setName,
    /** What to send, or null while something is missing. */
    chosen: currency && name.trim() ? { baseCurrency: currency, name: name.trim() } : null,
  }
}

/** The fields for a new book's base currency and name. */
export function NewBookFields({
  draft,
  currencies,
  disabled,
}: {
  draft: ReturnType<typeof useNewBookDraft>
  currencies: string[]
  disabled: boolean
}) {
  const { t } = useTranslation()
  return (
    <>
      <Select
        label={t('import.newBook.baseCurrency')}
        data={currencies}
        value={draft.currency}
        onChange={draft.setCurrency}
        searchable
        allowDeselect={false}
        disabled={disabled}
      />
      <TextInput
        label={t('import.newBook.name')}
        description={t('import.newBook.nameHint')}
        value={draft.name}
        onChange={(e) => draft.setName(e.currentTarget.value)}
        maxLength={MAX_BOOK_NAME}
        disabled={disabled}
      />
    </>
  )
}
