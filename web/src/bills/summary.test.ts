import { createI18n } from '../i18n'
import { ruleSummary, type Rule } from './summary'

const t = createI18n('en-US').t
const say = (rule: Partial<Rule>) =>
  ruleSummary(
    t,
    { frequency: 'monthly', intervalCount: 1, startOn: '2030-01-08', ...rule },
    'en-US',
  )

describe('ruleSummary', () => {
  it('says each frequency in words', () => {
    expect(say({ frequency: 'once' })).toBe('Once, on January 8, 2030')
    expect(say({ frequency: 'daily' })).toBe('Every day')
    expect(say({ frequency: 'daily', intervalCount: 3 })).toBe('Every 3 days')
    expect(say({ frequency: 'weekly', intervalCount: 2 })).toBe('Every 2 weeks on Tuesday')
    expect(say({ frequency: 'semi_monthly' })).toBe('Twice a month')
    expect(say({ frequency: 'semi_monthly', monthDay: 15, monthDay2: -1 })).toBe(
      'Twice a month, on day 15 and the last day',
    )
    expect(say({})).toBe('Every month on day 8')
    expect(say({ intervalCount: 3, monthDay: -1 })).toBe('Every 3 months on the last day')
    expect(say({ frequency: 'yearly' })).toBe('Every year in January on day 8')
  })

  it('takes a weekly rule’s weekday from its first coming date', () => {
    expect(say({ frequency: 'weekly', firstOn: '2030-01-11' })).toBe('Every week on Friday')
  })

  it('says how the series ends', () => {
    expect(say({ endOn: '2030-06-30', maxOccurrences: 4 })).toBe(
      'Every month on day 8, until June 30, 2030, 4 payments in all',
    )
  })
})
