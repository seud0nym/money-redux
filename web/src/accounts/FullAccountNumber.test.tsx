import { MantineProvider } from '@mantine/core'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createI18n } from '../i18n'
import { FullAccountNumber } from './FullAccountNumber'

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

function show() {
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <FullAccountNumber uid="a-1" />
      </I18nextProvider>
    </MantineProvider>,
  )
}

describe('FullAccountNumber', () => {
  beforeEach(() => get.mockReset())

  it('reads the number only when asked, and forgets it when hidden', async () => {
    get.mockResolvedValue({ data: { accountNumber: 'CANARY-0042' } })
    show()
    expect(get).not.toHaveBeenCalled()

    await userEvent.click(screen.getByRole('button', { name: 'Show' }))
    expect(await screen.findByText('CANARY-0042')).toBeInTheDocument()
    expect(get).toHaveBeenCalledWith('/api/accounts/{uid}/number', {
      params: { path: { uid: 'a-1' } },
    })

    await userEvent.click(screen.getByRole('button', { name: 'Hide' }))
    expect(screen.queryByText('CANARY-0042')).not.toBeInTheDocument()
  })

  it('says why a number is not shown', async () => {
    get.mockResolvedValue({ error: { code: 'SECRET_NEEDS_TLS', params: {} } })
    show()
    await userEvent.click(screen.getByRole('button', { name: 'Show' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/connection is not encrypted/)
  })
})
