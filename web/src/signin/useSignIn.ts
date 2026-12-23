import { type QueryClient, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { markUnauthorized, resetUnauthorized } from '../api/session'
import { ALWAYS, type Secret, SECRET_MUTATION } from '../book/useBook'

type SignInState = components['schemas']['SignInState']
export type UserItem = { name: string; self: boolean }

/** The generated types mark every string as one that may be missing; these never are. */
function userItems(list: components['schemas']['UserList']): UserItem[] {
  return (list.users ?? []).map((u) => ({ name: u.name ?? '', self: u.self }))
}

const SIGN_IN_KEY = ['sign-in']
const USERS_KEY = ['users']

/** Drops all the window holds of the book and of who was signed in, but not the sign-in's own state. */
export function forgetEverything(client: QueryClient) {
  client.removeQueries({ predicate: (q) => q.queryKey[0] !== SIGN_IN_KEY[0] })
  client.getMutationCache().clear()
}

/** What the sign-in screen shows; asked only once the server has refused this window's requests. */
export function useSignInState() {
  return useQuery({
    ...ALWAYS,
    queryKey: SIGN_IN_KEY,
    // Another tab may have signed in meanwhile, or another window made the first account.
    refetchOnWindowFocus: 'always',
    staleTime: 0,
    gcTime: 0,
    queryFn: async (): Promise<SignInState> => {
      const { data, error } = await api.GET('/api/sign-in')
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** Signs in, or makes the first account with the server's code; the app then starts afresh. */
export function useSignIn() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (input: { name: string; password: Secret; code?: Secret }) => {
      const body = { name: input.name, password: input.password.take() }
      const { error } = input.code
        ? await api.POST('/api/sign-in/first', { body: { ...body, code: input.code.take() } })
        : await api.POST('/api/sign-in', { body })
      if (error) throw apiError(error)
    },
    onSuccess: resetUnauthorized,
    onError: (e) => {
      // Another window was first: this one turns to the sign-in screen.
      if (e instanceof ApiError && e.code === 'SIGN_IN_ACCOUNT_EXISTS')
        void client.invalidateQueries({ queryKey: SIGN_IN_KEY })
    },
  })
}

/** Signs this browser out: every window of it turns to the sign-in screen. */
export function useSignOut() {
  return useMutation({
    ...ALWAYS,
    mutationFn: async () => {
      const { error } = await api.POST('/api/sign-out')
      if (error) throw apiError(error)
    },
    onSuccess: markUnauthorized,
  })
}

/** Everyone who can sign in. */
export function useUsers() {
  return useQuery({
    queryKey: USERS_KEY,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/users')
      if (error || !data) throw apiError(error)
      return userItems(data)
    },
  })
}

/** Adds an account, or removes one; both answer with who is left. */
export function useChangeUsers() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (input: { name: string; ownPassword: Secret; password?: Secret }) => {
      const body = { name: input.name, ownPassword: input.ownPassword.take() }
      const { data, error } = input.password
        ? await api.POST('/api/users', { body: { ...body, password: input.password.take() } })
        : await api.POST('/api/users/remove', { body })
      if (error || !data) throw apiError(error)
      return userItems(data)
    },
    onSuccess: (users) => client.setQueryData(USERS_KEY, users),
  })
}
