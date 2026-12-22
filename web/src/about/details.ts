import type { About } from './useAbout'

/** What the server, and an unstamped build, report for a value they do not know. */
const UNKNOWN = 'unknown'

/** `value`, or undefined if it is not known. */
export function known(value: string | undefined): string | undefined {
  return value && value !== UNKNOWN ? value : undefined
}

/** A build timestamp in the user's locale and the browser's time zone; undefined if not a date. */
export function formatTimestamp(iso: string | undefined, locale?: string): string | undefined {
  const date = new Date(known(iso) ?? '')
  if (Number.isNaN(date.getTime())) return undefined
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(date)
}

/**
 * The details as plain text for a bug report. The labels are fixed English and the values are as
 * the server sent them, so a report reads the same in any locale. Build and runtime values only:
 * never a path, a file name or anything from the book.
 */
export function detailsText(about: About, webCommit: string): string {
  return [
    'money-redux',
    `Version: ${about.version}`,
    `Commit: ${about.commit}`,
    `Web commit: ${webCommit || UNKNOWN}`,
    `Commit date: ${about.commitTime}`,
    `Build date: ${about.buildTime}`,
    `Uncommitted changes: ${about.dirty ? 'yes' : 'no'}`,
    `Mode: ${about.mode}`,
    `Database schema: ${about.schemaVersion ?? UNKNOWN}`,
    `SQLite: ${about.sqliteVersion}`,
    `Java: ${about.javaVersion}`,
  ].join('\n')
}
