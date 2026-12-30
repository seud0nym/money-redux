package io.github.seud0nym.moneyredux.server;

/**
 * Body of {@code GET /api/books/{id}/deletion}: what to tell and ask before a book is deleted.
 *
 * @param passwordNeeded whether the book's password is needed, or on a server one's own if that
 *     unlocks the book
 * @param setAside how many books that a restore set aside are beside it: they stay
 * @param secretsAllowed whether this window may send a password, which the deletion needs to be
 *     true whether or not the book has one
 */
public record BookDeletion(boolean passwordNeeded, int setAside, boolean secretsAllowed) {}
