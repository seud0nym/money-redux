import createClient from 'openapi-fetch';
import type { paths } from './schema';

/** Typed API client: paths and bodies come from the server's OpenAPI description. */
export const api = createClient<paths>({ baseUrl: '/' });
