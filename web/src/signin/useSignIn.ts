import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { markUnauthorizedLater, resetUnauthorized } from '../api/session'
import { ALWAYS, type Secret, SECRET_MUTATION } from '../book/useBook'

type SignInState = components['schemas']['SignInState']
export type UserItem = { id: string; name: string; self: boolean }

/** The generated types mark every string as one that may be missing; these never are. */
function userItems(list: components['schemas']['UserList']): UserItem[] {
  return (list.users ?? []).map((u) => ({ id: u.id ?? '', name: u.name ?? '', self: u.self }))
}

const SIGN_IN_KEY = ['sign-in']
const USERS_KEY = ['users']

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
      const signedOut = markUnauthorizedLater()
      const { error } = await api.POST('/api/sign-out')
      if (error) throw apiError(error)
      signedOut()
    },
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

/** The account shown has been removed since, or replaced by another with its name. */
export function isUserGone(error: unknown): boolean {
  return error instanceof ApiError && error.code === 'USER_GONE'
}

type UsersChange = { ownPassword: Secret } & (
  { add: { name: string; password: Secret } } | { remove: UserItem }
)

/** Adds an account, or removes the one shown: not another that has taken its name since. */
export function useChangeUsers() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (input: UsersChange) => {
      const ownPassword = input.ownPassword.take()
      const { error } =
        'add' in input
          ? await api.POST('/api/users', {
              body: { name: input.add.name, password: input.add.password.take(), ownPassword },
            })
          : await api.POST('/api/users/remove', { body: { id: input.remove.id, ownPassword } })
      if (error) throw apiError(error)
    },
    // Not the list in the answer: of two changes at once, the last to answer may be the older.
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: USERS_KEY })
    },
    onError: (e) => {
      if (isUserGone(e)) void client.invalidateQueries({ queryKey: USERS_KEY })
    },
  })
}

/** Changes one's own password: the server ends this user's other sessions, not this one. */
export function useChangePassword() {
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (input: { password: Secret; ownPassword: Secret }) => {
      const { error } = await api.POST('/api/users/password', {
        body: { password: input.password.take(), ownPassword: input.ownPassword.take() },
      })
      if (error) throw apiError(error)
    },
  })
}
