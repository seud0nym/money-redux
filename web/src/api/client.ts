import createClient from 'openapi-fetch'
import { markUnauthorized } from './session'
import type { paths } from './schema'

/** Typed client for the server API; the types are generated from /api/openapi.json by `npm run generate:api`. */
export const api = createClient<paths>({ baseUrl: '' })

// A 401 on any API call means the window's token is no longer accepted.
api.use({
  onResponse({ response }) {
    if (response.status === 401) markUnauthorized()
  },
})
