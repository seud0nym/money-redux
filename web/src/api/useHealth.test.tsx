import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { renderHook, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { useHealth } from './useHealth'

const get = vi.hoisted(() => vi.fn())
vi.mock('./client', () => ({ api: { GET: get } }))

function health() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return renderHook(() => useHealth(), {
    wrapper: ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    ),
  })
}

describe('useHealth', () => {
  afterEach(() => get.mockReset())

  // A 401 from it takes the window to the sign-in screen (client.test.ts); /api/health, which a
  // server answers to anyone, would not.
  it('asks the route that needs a session', async () => {
    get.mockResolvedValue({ response: new Response(null, { status: 204 }) })
    const { result } = health()
    await waitFor(() => expect(result.current.isSuccess).toBe(true))
    expect(get).toHaveBeenCalledWith('/api/session')
  })

  it('fails on an error answer with no body', async () => {
    get.mockResolvedValue({ response: new Response(null, { status: 502 }) })
    const { result } = health()
    await waitFor(() => expect(result.current.isError).toBe(true))
  })
})
