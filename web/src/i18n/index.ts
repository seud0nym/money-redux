import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import en from './locales/en.json';
import { pseudoCatalogue } from './pseudo';

export const PSEUDO_LOCALE = 'pseudo';

/** English, unless the address has ?lng=pseudo (the pseudo-locale, for finding text that is not translated). */
function initialLanguage(): string {
  if (
    typeof window !== 'undefined' &&
    new URLSearchParams(window.location.search).get('lng') === PSEUDO_LOCALE
  ) {
    return PSEUDO_LOCALE;
  }
  return 'en';
}

export async function setupI18n(language: string = initialLanguage()) {
  await i18n.use(initReactI18next).init({
    lng: language,
    fallbackLng: 'en',
    resources: {
      en: { translation: en },
      [PSEUDO_LOCALE]: { translation: pseudoCatalogue(en) },
    },
    interpolation: { escapeValue: false },
  });
  return i18n;
}

export default i18n;
