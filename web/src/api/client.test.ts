import { vi } from 'vitest'
import { webCommit } from '../about/webCommit'
import { api, sessionMiddleware } from './client'
import { formatScaled } from '../lib/scaled'
import { isUnauthorized, onBookLocked, resetUnauthorized, SESSION_HEADER } from './session'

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

describe('numbers past 2^53 in an answer', () => {
  /** An answer as the server writes it: the digits are in the text, where `JSON.stringify` would lose them. */
  const answering = (body: string) => ({
    baseUrl: 'http://canary.local',
    fetch: () =>
      Promise.resolve(new Response(body, { headers: { 'Content-Type': 'application/json' } })),
  })

  it('keeps every digit of a quantity and a price', async () => {
    const holding = '{"quantityE8":"9007199254740993","priceE10":"9223372036854775807"}'
    const body = `{"accounts":[{"uid":"a-1","holdings":[${holding}]}]}`
    const { data } = await api.GET('/api/investments', answering(body))
    const read = data?.accounts?.[0].holdings?.[0]
    expect(formatScaled(read?.quantityE8 ?? '', 8, 'en-US')).toBe('90,071,992.54740993')
    expect(formatScaled(read?.priceE10 ?? '', 10, 'en-US')).toBe('922,337,203.6854775807')
  })

  it.each(['9007199254740993', '-9007199254740992'])(
    'refuses an answer with an amount of %s, which it cannot read exactly',
    async (cents) => {
      const body = `{"accounts":[{"uid":"a-1","valueCents":${cents}}]}`
      await expect(api.GET('/api/investments', answering(body))).rejects.toMatchObject({
        code: 'FIGURE_TOO_LARGE',
      })
    },
  )

  it('lets the answer to a write through, as the write is done', async () => {
    const options = answering('{"txnUid":"v-1","amountCents":9007199254740992}')
    const params = { path: { uid: 'a-1' } }
    const { data } = await api.POST('/api/accounts/{uid}/valuations', {
      ...options,
      params,
      body: {} as never,
    })
    expect(data?.txnUid).toBe('v-1')
  })

  it('takes the largest amount that is exact, and numbers that are not whole', async () => {
    const body = '{"accounts":[{"uid":"a-1","valueCents":9007199254740991,"cashCents":0.5}]}'
    const { data } = await api.GET('/api/investments', answering(body))
    expect(data?.accounts?.[0].valueCents).toBe(Number.MAX_SAFE_INTEGER)
  })
})

describe('a window and the sign-in it shows', () => {
  beforeEach(() => resetUnauthorized())
  afterEach(() => resetUnauthorized())

  /** A server whose browser is signed in as `current`; answers as `SignIn.check` does. */
  let current: string
  const received = vi.fn()
  const fetch = async (request: Request) => {
    const sent = request.headers.get(SESSION_HEADER)
    received(request.method, sent)
    if (sent !== null && sent !== current) {
      return respond(401, { code: 'UNAUTHORIZED', params: {} })
    }
    const response = respond(200, {})
    response.headers.set(SESSION_HEADER, current)
    return response
  }
  const options = { baseUrl: 'http://canary.local', fetch }
  const read = () => api.GET('/api/settings', options)
  const save = () => api.PUT('/api/settings', { ...options, body: {} as never })

  beforeEach(() => {
    current = 'canary-first'
    received.mockClear()
  })

  it('does not save under the sign-in of another tab, and asks who is signed in', async () => {
    await read()
    current = 'canary-second'
    const { error } = await save()
    expect(received).toHaveBeenLastCalledWith('PUT', 'canary-first')
    expect(error).toMatchObject({ code: 'UNAUTHORIZED' })
    expect(isUnauthorized()).toBe(true)

    // The gate finds this browser signed in: the window starts again, as the other person's.
    resetUnauthorized()
    await read()
    await save()
    expect(received).toHaveBeenLastCalledWith('PUT', 'canary-second')
    expect(isUnauthorized()).toBe(false)
  })

  it.each(['answer', 'body'])(
    'stops a save still waiting for the %s of its read when the window signed in again',
    async (part) => {
      await read()
      let answer = () => {}
      const wait = new Promise<void>((resolve) => (answer = resolve))
      const slow = async (request: Request) => {
        const { headers } = await fetch(request)
        if (part === 'answer') await wait
        const body = new ReadableStream({
          async start(controller) {
            if (part === 'body') await wait
            controller.enqueue(new TextEncoder().encode('{}'))
            controller.close()
          },
        })
        return new Response(body, { status: 200, headers })
      }
      const readThenWrite = async () => {
        const { data } = await api.GET('/api/settings', { ...options, fetch: slow })
        if (data) await save()
      }
      const old = readThenWrite()
      await vi.waitFor(() => expect(received).toHaveBeenCalledTimes(2))
      // The answer's headers have been dealt with by now, if they were not held back.
      await new Promise((resolve) => setTimeout(resolve, 20))
      current = 'canary-second'
      resetUnauthorized()
      await read()
      answer()
      await expect(old).rejects.toMatchObject({ code: 'UNAUTHORIZED' })
      expect(received).not.toHaveBeenCalledWith('PUT', expect.anything())
      expect(isUnauthorized()).toBe(false)
    },
  )

  it('starts again when two sign-ins answered its first requests', async () => {
    const first = send()
    const second = send()
    const named = (id: string) => {
      const response = respond(200, {})
      response.headers.set(SESSION_HEADER, id)
      return response
    }
    await first(named('canary-first'))
    expect(isUnauthorized()).toBe(false)
    await second(named('canary-second'))
    expect(isUnauthorized()).toBe(true)
  })

  it('does not take the last sign-in from a late answer', async () => {
    const late = send()
    resetUnauthorized()
    const response = respond(200, {})
    response.headers.set(SESSION_HEADER, 'canary-old')
    await late(response)
    await read()
    expect(received).toHaveBeenLastCalledWith('GET', null)
    expect(isUnauthorized()).toBe(false)
  })

  it('names no sign-in in standalone, which has none', async () => {
    await check(respond(200, {}))
    await read()
    expect(received).toHaveBeenLastCalledWith('GET', null)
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
