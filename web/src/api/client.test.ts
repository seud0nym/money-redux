import { vi } from 'vitest'
import { webCommit } from '../about/webCommit'
import { api, sessionMiddleware } from './client'
import { isUnauthorized, onBookLocked, resetUnauthorized } from './session'

vi.mock('../about/webCommit', () => ({ webCommit: vi.fn(() => '') }))

const respond = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

/** Runs the middleware on a response, as the client does after each request. */
async function check(response: Response) {
  await send()(response)
}

/** Sends a request through the middleware; what it returns answers it. */
function send() {
  // Only these are read; the rest of the context does not matter here.
  const request = new Request('http://localhost/api/accounts')
  void sessionMiddleware.onRequest!({ request } as never)
  return (response: Response) => sessionMiddleware.onResponse!({ request, response } as never)
}

describe('api client session middleware', () => {
  afterEach(() => resetUnauthorized())

  it('ignores a late refusal of a request from before the last sign-in', async () => {
    const answerOld = send()
    resetUnauthorized()
    await answerOld(respond(401, { code: 'UNAUTHORIZED', params: {} }))
    expect(isUnauthorized()).toBe(false)
    await check(respond(401, { code: 'UNAUTHORIZED', params: {} }))
    expect(isUnauthorized()).toBe(true)
  })

  it.each(['UNLOCK_FAILED', 'BACKUP_PASSWORD_WRONG', 'BOOK_PASSWORD_WRONG', 'SIGN_IN_FAILED'])(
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

describe('api client build', () => {
  afterEach(() => vi.unstubAllEnvs())

  /** The build a save sends. */
  async function sent() {
    const fetch = vi.fn(async (request: Request) => {
      expect(request.method).toBe('PUT')
      return respond(200, {})
    })
    await api.PUT('/api/settings', { baseUrl: 'http://canary.local', body: {} as never, fetch })
    return fetch.mock.calls[0][0].headers.get('X-MoneyRedux-Build')
  }

  it('sends the commit the bundle was built from', async () => {
    vi.mocked(webCommit).mockReturnValueOnce('0123abcd')
    expect(await sent()).toBe('0123abcd')
  })

  it('says so when a bundle has no commit, as the server does', async () => {
    vi.stubEnv('PROD', true)
    expect(await sent()).toBe('unknown')
  })

  it('says so when it is not a bundle', async () => {
    expect(await sent()).toBe('dev')
  })
})
