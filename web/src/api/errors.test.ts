import { createI18n, PSEUDO_LOCALE } from '../i18n'
import { ApiError, apiError, errorText, fieldName, readFailure } from './errors'

const { t } = createI18n('en')

describe('apiError', () => {
  it('reads the code and keeps the params as strings', () => {
    const err = apiError({ code: 'BAD_REQUEST', params: { field: 'postedOn' } })
    expect(err).toBeInstanceOf(ApiError)
    expect(err).toBeInstanceOf(Error)
    expect(err.code).toBe('BAD_REQUEST')
    expect(err.params).toEqual({ field: 'postedOn' })
  })

  it('has empty params when the body gives none', () => {
    expect(apiError({ code: 'NOT_FOUND' }).params).toEqual({})
  })

  it('keeps only string param values', () => {
    const err = apiError({ code: 'X', params: { field: 'memo', line: 2 } })
    expect(err.params.field).toBe('memo')
    expect(typeof err.params.line === 'undefined' || typeof err.params.line === 'string').toBe(true)
  })

  it.each([undefined, null, 'oops', {}, { code: 5 }, 42])('gives UNKNOWN for %j', (body) => {
    const err = apiError(body)
    expect(err.code).toBe('UNKNOWN')
    expect(err.params).toEqual({})
  })
})

describe('fieldName', () => {
  it('is empty for no path', () => {
    expect(fieldName(t, undefined)).toBe('')
  })

  it('names a plain field from the catalogue', () => {
    expect(fieldName(t, 'postedOn')).toBe('Date')
    expect(fieldName(t, 'payeeUid')).toBe('Payee')
    expect(fieldName(t, 'newPayeeName')).toBe('Payee')
  })

  it('names a field of a split line with a one-based line number', () => {
    expect(fieldName(t, 'splits[1].amountCents')).toBe('Line 2: Amount')
    expect(fieldName(t, 'splits[0].categoryUid')).toBe('Line 1: Category')
  })

  it('names a split line itself', () => {
    expect(fieldName(t, 'splits[0]')).toBe('Line 1')
    expect(fieldName(t, 'splits[11]')).toBe('Line 12')
  })

  it('never echoes an unknown path', () => {
    expect(fieldName(t, 'CANARY_FIELD')).toBe('A field')
    expect(fieldName(t, 'splits[0].CANARY_FIELD')).not.toContain('CANARY')
    expect(fieldName(t, 'CANARY_FIELD')).not.toContain('CANARY')
  })
})

describe('readFailure', () => {
  it('says that an amount is too large, and keeps the words of the screen for the rest', () => {
    const tooLarge = new ApiError('FIGURE_TOO_LARGE')
    expect(readFailure(t, 'Canary not read.', null, tooLarge)).toBe(
      'An amount here is too large to be shown exactly, so it is not shown.',
    )
    expect(readFailure(t, 'Canary not read.', new ApiError('INTERNAL_ERROR'))).toBe(
      'Canary not read.',
    )
  })
})

describe('errorText', () => {
  it('fills the field into the message of the code', () => {
    const err = apiError({ code: 'BAD_REQUEST', params: { field: 'splits[1].amountCents' } })
    expect(errorText(t, err)).toBe('Line 2: Amount is not valid.')
  })

  it('uses a message without parameters as it is', () => {
    expect(errorText(t, apiError({ code: 'SPLITS_DO_NOT_SUM' }))).toBe(
      'The split lines do not add up to the amount.',
    )
  })

  it('falls back to the unknown text for a code the catalogue lacks', () => {
    const unknown = t('errors.UNKNOWN')
    expect(errorText(t, apiError({ code: 'CANARY_NO_SUCH_CODE' }))).toBe(unknown)
  })

  it('gives the unknown text for an error that is not an ApiError, never its message', () => {
    const text = errorText(t, new Error('CANARY_SECRET'))
    expect(text).toBe(t('errors.UNKNOWN'))
    expect(text).not.toContain('CANARY_SECRET')
    expect(errorText(t, 'CANARY_SECRET')).toBe(t('errors.UNKNOWN'))
    expect(errorText(t, undefined)).toBe(t('errors.UNKNOWN'))
  })

  it('never shows a raw message carried by an ApiError either', () => {
    const err = apiError({ code: 'NOT_FOUND', params: { field: 'CANARY_FIELD' } })
    err.message = 'CANARY_SECRET'
    expect(errorText(t, err)).not.toContain('CANARY')
  })

  describe.each([
    'CLIENT_NOT_ALLOWED',
    'HOST_NOT_ALLOWED',
    'PROXY_NOT_TRUSTED',
    'ORIGIN_NOT_ALLOWED',
  ])('access refusal %s', (code) => {
    it('has its own text, not the unknown one, and shows no value', () => {
      const text = errorText(t, apiError({ code, params: { field: 'CANARY_HOST' } }))
      expect(text).not.toBe(t('errors.UNKNOWN'))
      expect(text).toContain('Server mode access')
      expect(text).not.toMatch(/try again\.$/i)
      expect(text).not.toContain('CANARY')
    })

    it('has a text in the pseudo-locale too', () => {
      const pseudo = createI18n(PSEUDO_LOCALE).t
      expect(errorText(pseudo, apiError({ code }))).not.toBe(pseudo('errors.UNKNOWN'))
    })
  })

  it('gives each access refusal a different text', () => {
    const codes = [
      'CLIENT_NOT_ALLOWED',
      'HOST_NOT_ALLOWED',
      'PROXY_NOT_TRUSTED',
      'ORIGIN_NOT_ALLOWED',
    ]
    expect(new Set(codes.map((code) => errorText(t, apiError({ code })))).size).toBe(4)
  })
})
