function parts(isoDate: string): [number, number, number] {
  const [y, m, d] = isoDate.split('-').map(Number)
  return [y, m, d]
}

/** Formats a `YYYY-MM-DD` calendar date for `locale`; read as UTC, so no time zone shifts the day. */
export function formatDate(isoDate: string, locale?: string): string {
  return dateFormatter(locale)(isoDate)
}

/** A reusable formatter for `YYYY-MM-DD` dates, for formatting many dates with one `Intl` object. */
export function dateFormatter(locale?: string): (isoDate: string) => string {
  const format = new Intl.DateTimeFormat(locale, { dateStyle: 'short', timeZone: 'UTC' })
  return (isoDate) => {
    const [y, m, d] = parts(isoDate)
    return format.format(new Date(Date.UTC(y, m - 1, d)))
  }
}

/** The calendar date before a `YYYY-MM-DD` date, in the same form. */
export function dayBefore(isoDate: string): string {
  const [y, m, d] = parts(isoDate)
  return new Date(Date.UTC(y, m - 1, d - 1)).toISOString().slice(0, 10)
}

/** Today's calendar date where the user is, as `YYYY-MM-DD`. */
export function today(now = new Date()): string {
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`
}
