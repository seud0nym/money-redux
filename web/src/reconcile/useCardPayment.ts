import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'
import { refreshAfterBill } from '../bills/useBills'
import type { Bill } from '../bills/useBills'

export type CardPaymentOffer = components['schemas']['CardPaymentOffer']

/** What to offer to pay after a card's statement is finished. */
export function useCardPayment(statementUid: string) {
  return useQuery({
    gcTime: 0,
    queryKey: ['card-payment', statementUid],
    queryFn: async ({ signal }): Promise<CardPaymentOffer> => {
      const { data, error } = await api.GET('/api/statements/{uid}/payment', {
        params: { path: { uid: statementUid } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** Enters the bill's next occurrence, paying the card what was reviewed. */
export function usePayByBill(statementUid: string) {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async (pay: { bill: Bill; cardUid: string; cents: number; postedOn: string }) => {
      const { data, error } = await api.POST('/api/bills/{uid}/enter', {
        params: { path: { uid: pay.bill.scheduleUid ?? '' } },
        body: {
          occurrenceOn: pay.bill.occurrenceOn ?? '',
          // What the user reviewed: the server refuses a bill that has changed since.
          version: pay.bill.version,
          postedOn: pay.postedOn,
          cardAccountUid: pay.cardUid,
          cardAmountCents: pay.cents,
        },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => refreshAfterBill(client),
    // A refused one has changed or moved on elsewhere: show it as it is now.
    onError: () => {
      refreshAfterBill(client)
      void client.invalidateQueries({ queryKey: ['card-payment', statementUid] })
    },
  })
}
