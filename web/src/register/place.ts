/** The part of a register's address that names the transaction to open it at. */
export const TXN_PARAM = 'txn'

/** The transaction to open an account's list at, or that it was not found in the account. */
export type Start = { uid: string; date: string; investment: boolean } | 'not-found'

/**
 * The address of an account's page at one of its transactions.
 *
 * @param view the path of a view of the account's own, such as `/cash`
 */
export function atTransaction(accountUid: string, txnUid: string, view = ''): string {
  return `/accounts/${accountUid}${view}?${new URLSearchParams({ [TXN_PARAM]: txnUid }).toString()}`
}
