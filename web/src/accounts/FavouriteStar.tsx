import { ActionIcon, Text } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { useSetFavourite } from './useAccounts'

/** Marks or unmarks an account as a favourite, and says so when that could not be saved. */
export function FavouriteStar({
  uid,
  name,
  favourite,
}: {
  uid: string
  name: string
  favourite: boolean
}) {
  const { t } = useTranslation()
  const save = useSetFavourite()
  const stale = save.error instanceof ApiError && save.error.code === 'STALE'
  // Decorative glyph, not user-facing text.
  const glyph = favourite ? '\u2605' : '\u2606'
  return (
    <>
      <ActionIcon
        variant="subtle"
        mr="xs"
        aria-pressed={favourite}
        aria-label={t('accounts.favouriteNamed', { name })}
        loading={save.isPending}
        onClick={() => save.mutate({ uid, favourite: !favourite })}
      >
        <span aria-hidden="true">{glyph}</span>
      </ActionIcon>
      {save.isError && (
        <Text c="red" size="sm" role="alert">
          {stale ? t('accounts.favouriteStale', { name }) : errorText(t, save.error)}
        </Text>
      )}
    </>
  )
}
