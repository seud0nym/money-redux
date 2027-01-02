import type { TFunction } from 'i18next'

/**
 * An error as the server reports it, or as the UI checks it before sending: a code and structural
 * parameters (such as `field`), never a sentence. Turned into text by {@link errorText}.
 */
export class ApiError extends Error {
  readonly code: string
  readonly params: Record<string, string>

  constructor(code: string, params: Record<string, string> = {}) {
    super(code)
    this.name = 'ApiError'
    this.code = code
    this.params = params
  }
}

/** True for a book with no base currency: there is nothing to add up, which is not a failure. */
export function isNoBaseCurrency(err: unknown): boolean {
  return err instanceof ApiError && err.code === 'NO_BASE_CURRENCY'
}

/** The error body of a failed request (`{code, params}`) as an {@link ApiError}; `UNKNOWN` if it is not one. */
export function apiError(body: unknown): ApiError {
  if (typeof body !== 'object' || body === null) return new ApiError('UNKNOWN')
  const { code, params } = body as { code?: unknown; params?: unknown }
  if (typeof code !== 'string' || !code) return new ApiError('UNKNOWN')
  const out: Record<string, string> = {}
  if (typeof params === 'object' && params !== null) {
    for (const [k, v] of Object.entries(params)) {
      if (typeof v === 'string') out[k] = v
    }
  }
  return new ApiError(code, out)
}

const LINE = /^(?:splits|lines)\[(\d+)\](?:\.(\w+))?$/
/** Keys under `errors.field` that are templates, not field names. */
const TEMPLATES = new Set(['line', 'lineOnly', 'other'])

/**
 * The name of the field an error names, such as `postedOn` or `splits[1].amountCents` ("Line 2:
 * Amount"). A field the catalogue does not know is named generically, never by its raw path.
 */
export function fieldName(t: TFunction, path?: string): string {
  if (!path) return ''
  const named = (field: string) =>
    /^\w+$/.test(field) && !TEMPLATES.has(field) && t(`errors.field.${field}`, { defaultValue: '' })
      ? t(`errors.field.${field}`)
      : t('errors.field.other')
  const line = LINE.exec(path)
  if (line) {
    const n = Number(line[1]) + 1
    return line[2]
      ? t('errors.field.line', { line: n, field: named(line[2]) })
      : t('errors.field.lineOnly', { line: n })
  }
  return named(path)
}

/**
 * What a screen says when it could not be read: that an amount is too large, as reading again cannot help, or
 * else `text`, its own words for a failed read.
 */
export function readFailure(t: TFunction, text: string, ...errors: unknown[]): string {
  const tooLarge = errors.some((e) => e instanceof ApiError && e.code === 'FIGURE_TOO_LARGE')
  return tooLarge ? t('errors.FIGURE_TOO_LARGE') : text
}

/** The text for an error: an {@link ApiError}'s code and parameters, else a generic message. */
export function errorText(t: TFunction, err: unknown): string {
  if (
    err instanceof ApiError &&
    /^[A-Z_]+$/.test(err.code) &&
    t(`errors.${err.code}`, { defaultValue: '' })
  ) {
    // Only the field and a whole number of seconds are shown: a parameter the UI does not know
    // might carry a value.
    const seconds = err.params.retryAfterSeconds
    return t(`errors.${err.code}`, {
      field: fieldName(t, err.params.field),
      seconds: seconds && /^\d{1,6}$/.test(seconds) ? Number(seconds) : '',
    })
  }
  return t('errors.UNKNOWN')
}
