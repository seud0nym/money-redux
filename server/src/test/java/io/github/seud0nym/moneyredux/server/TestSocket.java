package io.github.seud0nym.moneyredux.server;

import java.net.URI;
import java.net.http.WebSocket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * A window's WebSocket, as a test opens it. Every test that wants a socket the server accepts opens
 * it here.
 *
 * <p>The client's handshake can finish before the server has counted the window and added it to
 * those it sends to. So {@link #open} returns only once the server has sent the socket its first
 * message, or closed it: after that, the window is counted and misses no later news of its book.
 */
public final class TestSocket {

  /** A socket with no book is told nothing until the server's next "alive", 3 s at most. */
  private static final long FIRST_MESSAGE_SECONDS = 10;

  public final WebSocket ws;

  /** What the socket has been sent, whole messages, oldest first. */
  public final List<String> messages;

  /** Completes with the code the server closed the socket with. */
  public final CompletableFuture<Integer> closed;

  private TestSocket(WebSocket ws, List<String> messages, CompletableFuture<Integer> closed) {
    this.ws = ws;
    this.messages = messages;
    this.closed = closed;
  }

  /**
   * Opens the socket. A refused upgrade is an {@link java.util.concurrent.ExecutionException}.
   *
   * @param builder with the headers the upgrade is to send
   */
  public static TestSocket open(WebSocket.Builder builder, URI uri) throws Exception {
    return open(builder, uri, new CopyOnWriteArrayList<>());
  }

  /** As {@link #open(WebSocket.Builder, URI)}, with the messages added to {@code messages}. */
  public static TestSocket open(WebSocket.Builder builder, URI uri, List<String> messages)
      throws Exception {
    CompletableFuture<Integer> closed = new CompletableFuture<>();
    CompletableFuture<Void> heard = new CompletableFuture<>();
    WebSocket ws =
        builder
            .buildAsync(
                uri,
                new WebSocket.Listener() {
                  // One message may arrive in several parts.
                  private final StringBuilder part = new StringBuilder();

                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                    part.append(data);
                    if (last) {
                      messages.add(part.toString());
                      part.setLength(0);
                      heard.complete(null);
                    }
                    w.request(1);
                    return null;
                  }

                  @Override
                  public CompletionStage<?> onClose(WebSocket w, int status, String reason) {
                    closed.complete(status);
                    heard.complete(null);
                    return null;
                  }

                  @Override
                  public void onError(WebSocket w, Throwable error) {
                    closed.completeExceptionally(error);
                    heard.completeExceptionally(error);
                  }
                })
            .get(5, TimeUnit.SECONDS);
    try {
      heard.get(FIRST_MESSAGE_SECONDS, TimeUnit.SECONDS);
    } catch (Exception e) {
      ws.abort();
      throw e;
    }
    return new TestSocket(ws, messages, closed);
  }
}
