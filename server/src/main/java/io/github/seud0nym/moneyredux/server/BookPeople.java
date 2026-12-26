package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * Who may open a book on a server.
 *
 * @param people those who may
 * @param others everyone else it could be shared with: whoever has an account here, or has signed
 *     in through the OIDC provider
 */
public record BookPeople(List<BookPerson> people, List<BookPerson> others) {

  /**
   * @param id for the requests that add or remove them; until the server restarts
   * @param name the account's; or the one the provider gave, which is the person's {@code sub} if
   *     it gave none, as whoever shares a book could not tell who they are otherwise
   * @param self this is who is signed in
   * @param oidc they sign in through the OIDC provider, and have no account here
   */
  public record BookPerson(String id, String name, boolean self, boolean oidc) {}
}
