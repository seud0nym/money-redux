import { QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { I18nextProvider } from 'react-i18next'
import { BrowserRouter } from 'react-router-dom'
import favicon from '@brand/favicon.svg'
import { createQueryClient } from './api/queryClient'
import { App } from './app/App'
import { takeStillUnlocked } from './book/stillUnlocked'
import { createI18n, initialLocale } from './i18n'

document.querySelector<HTMLLinkElement>('link[rel="icon"]')!.href = favicon

const i18n = createI18n(initialLocale(window.location.search))
const queryClient = createQueryClient()
const stillUnlocked = takeStillUnlocked()

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <I18nextProvider i18n={i18n}>
      <QueryClientProvider client={queryClient}>
        <BrowserRouter>
          <App stillUnlocked={stillUnlocked} />
        </BrowserRouter>
      </QueryClientProvider>
    </I18nextProvider>
  </StrictMode>,
)
