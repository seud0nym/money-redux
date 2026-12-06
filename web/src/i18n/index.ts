import i18n from 'i18next'
import { initReactI18next } from 'react-i18next'
import en from './en.json'
import { pseudoTree } from './pseudo'

/** The pseudo-locale (development aid), generated from the English catalogue. Select it with ?lng=pseudo. */
export const PSEUDO_LOCALE = 'pseudo'

export function createI18n(lng = 'en') {
  const instance = i18n.createInstance()
  void instance.use(initReactI18next).init({
    lng,
    fallbackLng: 'en',
    resources: {
      en: { translation: en },
      [PSEUDO_LOCALE]: { translation: pseudoTree(en) },
    },
    interpolation: { escapeValue: false },
    initAsync: false,
  })
  return instance
}

/** English unless the page address asks for the pseudo-locale (?lng=pseudo). */
export function initialLocale(search: string): string {
  return new URLSearchParams(search).get('lng') === PSEUDO_LOCALE ? PSEUDO_LOCALE : 'en'
}
