import { useQuery } from '@tanstack/react-query'
import { createContext, useContext, useMemo, type ReactNode } from 'react'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import { intlLocale } from '../lib/money'
import type { UserSettings } from './useSettings'

/** Cache key of the settings the whole UI formats with; kept for the life of the page. */
export const FORMAT_SETTINGS_KEY = ['format-settings']

/** The settings that shape formatting; all undefined (the browser's locale) until they are loaded. */
export interface FormatSettings {
  /** The `Intl` locale: the stored user locale, or the browser's while loading or if unusable. */
  locale: string | undefined
  fyStartMonth: number | undefined
  fyStartDay: number | undefined
  /** ISO day of the week, 1 (Monday) to 7 (Sunday). */
  firstDayOfWeek: number | undefined
}

const BROWSER: FormatSettings = {
  locale: undefined,
  fyStartMonth: undefined,
  fyStartDay: undefined,
  firstDayOfWeek: undefined,
}

const FormatSettingsContext = createContext<FormatSettings>(BROWSER)

/**
 * The one place that supplies the user's stored locale to `Intl` formatting. It reads `/api/settings`
 * into a cache that saving the settings updates, so a change reformats the page without a reload.
 * Children render once the read has settled; a failed read leaves the browser's locale in use.
 */
export function FormatSettingsProvider({ children }: { children: ReactNode }) {
  const { data, isPending } = useQuery({
    queryKey: FORMAT_SETTINGS_KEY,
    retry: false,
    staleTime: Infinity,
    queryFn: async (): Promise<UserSettings> => {
      const { data, error } = await api.GET('/api/settings')
      if (error || !data) throw apiError(error)
      return data
    },
  })
  const value = useMemo<FormatSettings>(
    () =>
      data
        ? {
            locale: data.locale ? intlLocale(data.locale) : undefined,
            fyStartMonth: data.fyStartMonth,
            fyStartDay: data.fyStartDay,
            firstDayOfWeek: data.firstDayOfWeek,
          }
        : BROWSER,
    [data],
  )
  // Nothing is shown until the read settles: a form opened before then would format its amounts with
  // the browser's locale and parse them with the stored one once it arrived, changing their meaning.
  if (isPending) return null
  return <FormatSettingsContext.Provider value={value}>{children}</FormatSettingsContext.Provider>
}

/** The user's format settings (see {@link FormatSettingsProvider}). */
export function useFormatSettings(): FormatSettings {
  return useContext(FormatSettingsContext)
}

/** The locale to pass to every `Intl` formatter; undefined means the browser's. */
export function useFormatLocale(): string | undefined {
  return useContext(FormatSettingsContext).locale
}
