import createClient, { type Middleware } from 'openapi-fetch'
import { markBookLocked, markUnauthorized } from './session'
import type { paths } from './schema'

/** Typed client for the server API; the types are generated from /api/openapi.json by `npm run generate:api`. */
export const api = createClient<paths>({ baseUrl: '' })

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

/** What every response is checked for: a lost session, or a book locked since the page loaded. */
export const sessionMiddleware: Middleware = {
  async onResponse({ response }) {
    // A 401 means the window's token is no longer accepted, except a wrong book password
    // (UNLOCK_FAILED), which is an answer to the request, not the end of the session.
    if (response.status === 401 && (await codeOf(response)) !== 'UNLOCK_FAILED') {
      markUnauthorized()
    }
    // The book was locked from another window, or the server restarted locked: show the unlock screen.
    if (response.status === 423) markBookLocked()
  },
}

api.use(sessionMiddleware)
