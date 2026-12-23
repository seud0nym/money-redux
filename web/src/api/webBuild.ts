import { webCommit } from '../about/webCommit'

/** Carries {@link webBuild} on every request (the server's `WebBuildGuard`). */
export const BUILD_HEADER = 'X-MoneyRedux-Build'

/**
 * The build this web app tells the server it is: the commit it was built from, `unknown` for a
 * bundle built without a git checkout, or `dev` when it is not a bundle (the dev server and tests).
 */
export function webBuild(): string {
  return webCommit() || (import.meta.env.PROD ? 'unknown' : 'dev')
}
