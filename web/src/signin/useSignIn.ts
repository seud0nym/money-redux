import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { markUnauthorizedLater, resetUnauthorized } from '../api/session'
import { leaveFor } from './leaveFor'
import {
  ALWAYS,
  MACHINE_KEY_MUTATION,
  type Secret,
  SECRET_MUTATION,
  SIGN_IN_UNLOCK_KEY,
} from '../book/useBook'

type SignInState = components['schemas']['SignInState']
export type UserItem = { id: string; name: string; self: boolean }
export type BookPersonItem = { id: string; name: string; self: boolean; oidc: boolean }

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

/**
 * Takes this browser to the OIDC provider to sign in. It comes back to the server, which leads it to
 * the app: signed in, or with why not in the address ({@link useOidcError}).
 */
export function useOidcSignIn() {
  return useMutation({
    ...ALWAYS,
    mutationFn: async () => {
      const { data, error } = await api.POST('/api/sign-in/oidc')
      if (error || !data?.url) throw apiError(error)
      leaveFor(data.url)
    },
  })
}

/** The parameter of the app's address that says why an OIDC sign-in failed (`SignInHandler`). */
const OIDC_ERROR = 'signInError'
/** The codes it may hold; anything else is not the server's, as anyone can write an address. */
const OIDC_ERRORS = new Set([
  'OIDC_SIGN_IN_FAILED',
  'OIDC_USER_NOT_ALLOWED',
  'OIDC_UNAVAILABLE',
  'SECRET_NEEDS_TLS',
])

/** Why the OIDC sign-in this window comes back from failed, if it did; then takes it off the address. */
export function useOidcError(): ApiError | undefined {
  const [params, setParams] = useSearchParams()
  const [code] = useState(() => params.get(OIDC_ERROR))
  const shown = params.has(OIDC_ERROR)
  useEffect(() => {
    if (!shown) return
    setParams(
      (now) => {
        const left = new URLSearchParams(now)
        left.delete(OIDC_ERROR)
        return left
      },
      { replace: true },
    )
  }, [shown, setParams])
  return code !== null && OIDC_ERRORS.has(code) ? new ApiError(code) : undefined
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

/** Everyone with an account to sign in with, and whether others sign in through an OIDC provider. */
export function useUsers() {
  return useQuery({
    queryKey: USERS_KEY,
    // Another window or browser may have changed the accounts, or a change may since be on disk.
    refetchOnWindowFocus: 'always',
    queryFn: async () => {
      const { data, error } = await api.GET('/api/users')
      if (error || !data) throw apiError(error)
      return { users: userItems(data), oidc: data.oidc, unsynced: data.unsynced }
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
    /** Gives the id of the account added: its name may not be quite the one typed. */
    mutationFn: async (input: UsersChange): Promise<string | undefined> => {
      const ownPassword = input.ownPassword.take()
      const { data, error } =
        'add' in input
          ? await api.POST('/api/users', {
              body: { name: input.add.name, password: input.add.password.take(), ownPassword },
            })
          : await api.POST('/api/users/remove', { body: { id: input.remove.id, ownPassword } })
      if (error) throw apiError(error)
      return data?.added ?? undefined
    },
    // Not the list in the answer: of two changes at once, the last to answer may be the older.
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: USERS_KEY })
      void client.invalidateQueries({ queryKey: ['book-people'] })
    },
    onError: (e) => {
      if (isUserGone(e)) {
        void client.invalidateQueries({ queryKey: USERS_KEY })
        void client.invalidateQueries({ queryKey: ['book-people'] })
      }
    },
  })
}

export type BookPeople = { people: BookPersonItem[]; others: BookPersonItem[] }

/** Everyone who may open the book in use, and everyone else who could be offered it. */
export function useBookPeople(bookId: string | null) {
  return useQuery({
    ...ALWAYS,
    enabled: bookId !== null,
    queryKey: ['book-people', bookId],
    refetchOnWindowFocus: 'always',
    queryFn: async (): Promise<BookPeople> => {
      const { data, error } = await api.GET('/api/books/{id}/people', {
        params: { path: { id: bookId as string } },
      })
      if (error || !data) throw apiError(error)
      const person = (items: typeof data.people) =>
        (items ?? []).map((item) => ({
          id: item.id ?? '',
          name: item.name ?? '',
          self: item.self,
          oidc: item.oidc,
        }))
      return { people: person(data.people), others: person(data.others) }
    },
  })
}

/** Adds or removes someone in the book in use. */
export function useChangeBookPerson(bookId: string | null) {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (input: {
      person: Pick<BookPersonItem, 'id'>
      remove: boolean
      ownPassword?: Secret
    }): Promise<void> => {
      const ownPassword = input.ownPassword?.take()
      const body = {
        id: input.person.id,
        ...(ownPassword === undefined ? {} : { ownPassword }),
      }
      const { error } = input.remove
        ? await api.POST('/api/books/{id}/people/remove', {
            params: { path: { id: bookId as string } },
            body,
          })
        : await api.POST('/api/books/{id}/people', {
            params: { path: { id: bookId as string } },
            body,
          })
      if (error) throw apiError(error)
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: ['book-people', bookId] })
      void client.invalidateQueries({ queryKey: ['books'] })
    },
  })
}

/** Uses the one-time server code to make lost book lists usable again. */
export function useOpenBooksWithCode() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (code: Secret): Promise<void> => {
      const { error } = await api.POST('/api/books/code', { body: { code: code.take() } })
      if (error) throw apiError(error)
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: ['books'] })
    },
  })
}

/** Changes one's own password: the server ends this user's other sessions, not this one. */
export function useChangePassword() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (input: { password: Secret; ownPassword: Secret }) => {
      const { error } = await api.POST('/api/users/password', {
        body: { password: input.password.take(), ownPassword: input.ownPassword.take() },
      })
      if (error) throw apiError(error)
    },
    // The new password unlocks the book if the old one did; if it could not, it does not now.
    onSuccess: () => {
      // The accounts were written again, which the list says if it might not last.
      void client.invalidateQueries({ queryKey: USERS_KEY })
      void client.invalidateQueries({ queryKey: SIGN_IN_UNLOCK_KEY })
    },
  })
}

/** Whether this person's sign-in password also unlocks the open, encrypted book. */
export function useSignInUnlock() {
  return useQuery({
    ...ALWAYS,
    queryKey: SIGN_IN_UNLOCK_KEY,
    // Another window may have changed it meanwhile.
    refetchOnWindowFocus: 'always',
    queryFn: async () => {
      const { data, error } = await api.GET('/api/users/book-unlock')
      if (error || !data) throw apiError(error)
      return data.on
    },
  })
}

/**
 * Lets one's own password unlock the book, with the book's own password too, or stops it. A change
 * of the book's keys waits for it, as it does for one of the machine key.
 */
export function useChangeSignInUnlock() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationKey: MACHINE_KEY_MUTATION,
    mutationFn: async (input: { ownPassword: Secret; bookPassword?: Secret }) => {
      const ownPassword = input.ownPassword.take()
      const { data, error } = input.bookPassword
        ? await api.POST('/api/users/book-unlock', {
            body: { ownPassword, bookPassword: input.bookPassword.take() },
          })
        : await api.POST('/api/users/book-unlock/off', { body: { ownPassword } })
      if (error || !data) throw apiError(error)
      return data.on
    },
    // A read still on its way, or begun meanwhile, must not overwrite what this change sets.
    onMutate: () => client.cancelQueries({ queryKey: SIGN_IN_UNLOCK_KEY }),
    onSuccess: (on) => {
      void client.cancelQueries({ queryKey: SIGN_IN_UNLOCK_KEY })
      client.setQueryData(SIGN_IN_UNLOCK_KEY, on)
    },
    // Turning it on writes the accounts file, even if the book then refuses, which may change
    // whether the list says the last change will survive a power cut.
    onSettled: () => {
      void client.invalidateQueries({ queryKey: USERS_KEY })
    },
  })
}
