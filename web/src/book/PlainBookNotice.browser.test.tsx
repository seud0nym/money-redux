import { AppShell, MantineProvider } from '@mantine/core'
import '@mantine/core/styles.css'
import { cleanup, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { page } from 'vitest/browser'
import { PSEUDO_LOCALE, createI18n } from '../i18n'
import { PlainBookNotice } from './PlainBookNotice'

vi.mock('./useBook', () => ({
  useKnownBookState: () => ({ state: 'UNLOCKED', encrypted: false }),
}))

afterEach(cleanup)

describe.each(['en', PSEUDO_LOCALE])('plain book notice layout (%s)', (language) => {
  it('keeps the Encrypt button label readable at 360 px', async () => {
    await page.viewport(360, 700)
    render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n(language)}>
          <MemoryRouter>
            <AppShell padding="md">
              <AppShell.Main>
                <PlainBookNotice />
              </AppShell.Main>
            </AppShell>
          </MemoryRouter>
        </I18nextProvider>
      </MantineProvider>,
    )

    const button = await screen.findByRole('button', {
      name: createI18n(language).t('book.notice.encrypt'),
    })
    expect(button.scrollWidth).toBeLessThanOrEqual(button.clientWidth)
    const notice = screen.getByRole('status')
    expect(button.getBoundingClientRect().right).toBeLessThanOrEqual(
      notice.getBoundingClientRect().right,
    )
  })
})
