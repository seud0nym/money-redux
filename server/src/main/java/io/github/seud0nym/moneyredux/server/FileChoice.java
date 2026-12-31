package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.standalone.PlaceRisk;
import io.javalin.openapi.OpenApiNullable;

/**
 * A file or folder that the user is asked for with the system's dialog, or has chosen there.
 *
 * @param id what the requests that use it name it by; its path stays in the server
 * @param folder the folder chosen, or the one of the file chosen; null before that
 * @param risk why that folder may be a bad place for a book, if anything tells; else null
 */
public record FileChoice(
    String id,
    FileChoiceState state,
    @OpenApiNullable String folder,
    @OpenApiNullable PlaceRisk risk) {
  @Override
  public String toString() {
    // The folder is the user's: never in a log or an error, even by accident.
    return "FileChoice[]";
  }
}
