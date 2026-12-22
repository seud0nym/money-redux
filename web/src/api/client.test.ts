import { vi } from 'vitest'
import { sessionMiddleware } from './client'
import { isUnauthorized, onBookLocked, resetUnauthorized } from './session'

const respond = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

/** Runs the middleware on a response, as the client does after each request. */
async function check(response: Response) {
  // Only the response is read; the rest of the context does not matter here.
  await sessionMiddleware.onResponse!({ response } as never)
}

describe('api client session middleware', () => {
  afterEach(() => resetUnauthorized())

  it.each(['UNLOCK_FAILED', 'BACKUP_PASSWORD_WRONG'])(
    'does not end the session on a wrong password (%s)',
    async (code) => {
      const response = respond(401, { code, params: {} })
      await check(response)
      expect(isUnauthorized()).toBe(false)
      // The body is still there for the caller.
      expect(await response.json()).toEqual({ code, params: {} })
    },
  )

  it('ends the session when the token is refused', async () => {
    await check(respond(401, { code: 'UNAUTHORIZED', params: {} }))
    expect(isUnauthorized()).toBe(true)
  })

  it('tells the book gate when a book route answers 423', async () => {
    const heard = vi.fn()
    const stop = onBookLocked(heard)
    await check(respond(423, { code: 'BOOK_LOCKED', params: {} }))
    expect(heard).toHaveBeenCalledTimes(1)
    stop()
  })
})
