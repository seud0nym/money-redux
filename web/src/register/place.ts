/** The part of a register's address that names the transaction to open it at. */
export const TXN_PARAM = 'txn'

/** The address of an account's register at one of its transactions. */
export function atTransaction(accountUid: string, txnUid: string): string {
  return `/accounts/${accountUid}?${new URLSearchParams({ [TXN_PARAM]: txnUid }).toString()}`
}
