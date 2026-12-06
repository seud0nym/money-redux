import createClient from 'openapi-fetch'
import type { paths } from './schema'

/** Typed client for the server API; the types are generated from /api/openapi.json by `npm run generate:api`. */
export const api = createClient<paths>({ baseUrl: '' })
