import createClient, { type Middleware } from 'openapi-fetch'
import {
  markBookLocked,
  markUnauthorizedLater,
  noteSessionLater,
  SESSION_HEADER,
  sessionHeaders,
  signedInAgainLater,
} from './session'
import { ApiError } from './errors'
import { holdsInexact } from './exact'
import type { paths } from './schema'
import { BUILD_HEADER, webBuild } from './webBuild'
import { bookForgottenLater, bookHeaders, bookTurnedLater } from './whichBook'

const client = createClient<paths>({ baseUrl: '' })

/**
 * A request whose answer is an error once the window has signed in again, or turned to another book:
 * whoever asked was on the screens of the last one. Given the answer, a save that reads before it writes would go on, and its
 * write would go out as the new sign-in's, or to the new book. Checked here and not in a middleware, which runs before
 * the answer's body has arrived. It does not say that the server refused: a write may be done.
 */
function forTheseScreens<F extends (...args: never[]) => Promise<unknown>>(send: F): F {
  return (async (...args: Parameters<F>) => {
    const signedInAgain = signedInAgainLater()
    const bookTurned = bookTurnedLater()
    const answer = await send(...args)
    if (signedInAgain()) throw new ApiError('UNAUTHORIZED')
    if (bookTurned()) throw new ApiError('BOOK_CLOSED')
    return answer
  }) as F
}

/**
 * For a request that takes the window's own book away: the server closes the book's windows before
 * it answers, so the window may have turned by then, and what came of the request must still be
 * heard. An answer that comes after the session has ended, or for another sign-in, is refused.
 */
function forThisSignIn<F extends (...args: never[]) => Promise<unknown>>(send: F): F {
  return (async (...args: Parameters<F>) => {
    const signedInAgain = signedInAgainLater()
    const sessionEnded = bookForgottenLater()
    const answer = await send(...args)
    if (signedInAgain() || sessionEnded()) throw new ApiError('UNAUTHORIZED')
    return answer
  }) as F
}

/**
 * For a read: refused if it holds a number that was not read exactly, so that no screen shows a wrong figure as
 * if it were right. Quantities and prices arrive as strings, so only a money amount can be that large, and only
 * from an import or worked out from others, such as a balance (docs/architecture.md, Large numbers). The answer
 * to a write is let through: the write is done, and must not look refused.
 */
function exactly<F extends (...args: never[]) => Promise<unknown>>(send: F): F {
  return (async (...args: Parameters<F>) => {
    const answer = await send(...args)
    if (holdsInexact((answer as { data?: unknown }).data)) throw new ApiError('FIGURE_TOO_LARGE')
    return answer
  }) as F
}

/** Apart, so that it keeps the types of `client.GET`. */
const read = forTheseScreens(client.GET)

/** Typed client for the server API; the types are generated from /api/openapi.json by `npm run generate:api`. */
export const api = {
  GET: exactly(read),
  POST: forTheseScreens(client.POST),
  PUT: forTheseScreens(client.PUT),
  DELETE: forTheseScreens(client.DELETE),
  /** See {@link forThisSignIn}. */
  POST_OUTLIVING_BOOK: forThisSignIn(client.POST),
}

/** The error code of a failed response, read from a copy so the caller can still read the body. */
async function codeOf(response: Response): Promise<string | undefined> {
  try {
    const body: unknown = await response.clone().json()
    if (typeof body === 'object' && body !== null && 'code' in body) {
      const code = (body as { code: unknown }).code
      return typeof code === 'string' ? code : undefined
    }
  } catch {
    // Not JSON: no code.
  }
  return undefined
}

/** Answers to a password typed for the book, for a backup or to sign in: a 401, but not the end of the session. */
const WRONG_PASSWORD = new Set([
  'UNLOCK_FAILED',
  'BACKUP_PASSWORD_WRONG',
  'BOOK_PASSWORD_WRONG',
  'SIGN_IN_FAILED',
])

/** What an answer is handled with, noted as its request started. */
const startNow = () => ({
  /** For a 401. */
  refused: markUnauthorizedLater(),
  /** For the sign-in the answer names. */
  answered: noteSessionLater(),
})
const pending = new WeakMap<Request, ReturnType<typeof startNow>>()

/**
 * Ties every request to the sign-in this window shows, and checks every response for a lost session,
 * another sign-in, or a book locked since the page loaded.
 */
export const sessionMiddleware: Middleware = {
  onRequest({ request }) {
    pending.set(request, startNow())
    for (const [name, value] of Object.entries(sessionHeaders())) request.headers.set(name, value)
    return request
  },
  async onResponse({ request, response }) {
    const started = pending.get(request)
    // A 401 means the window's token or session is no longer accepted, except a wrong password, which is an
    // answer to the request.
    if (response.status === 401 && !WRONG_PASSWORD.has((await codeOf(response)) ?? '')) {
      started?.refused()
    }
    started?.answered(response.headers.get(SESSION_HEADER))
    // The book was locked from another window, or the server restarted locked: show the unlock screen.
    if (response.status === 423) markBookLocked()
  },
}

/** Says which build this web app is: the server refuses a write from another than its own. */
export const buildMiddleware: Middleware = {
  onRequest({ request }) {
    request.headers.set(BUILD_HEADER, webBuild())
    return request
  },
}

/** Says which book this window shows. A route that is for no book ignores it. */
export const bookMiddleware: Middleware = {
  onRequest({ request }) {
    for (const [name, value] of Object.entries(bookHeaders())) request.headers.set(name, value)
    return request
  },
}

client.use(sessionMiddleware, buildMiddleware, bookMiddleware)
