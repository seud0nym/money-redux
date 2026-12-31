package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.standalone.FileDialog;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.Map;
import java.util.Set;

/**
 * Standalone only: the system's file dialog, which the app shows on this PC, and what the user
 * chose in it ({@link FileChoices}). A server has no such routes: its users sit elsewhere.
 */
final class FileChoicesHandler {

  static final String PATH = "/api/file-choices";
  static final String ONE_PATH = "/api/file-choices/{id}";
  static final String CANCEL_PATH = "/api/file-choices/{id}/cancel";

  private static final String ID = "id";
  private static final String KIND = "kind";

  private static final Map<String, FileDialog.Kind> KINDS =
      Map.of("BOOK", FileDialog.Kind.BOOK, "FOLDER", FileDialog.Kind.FOLDER);

  private FileChoicesHandler() {}

  /**
   * Request of {@code POST /api/file-choices}.
   *
   * @param kind a book's file, or a folder
   */
  public record AskForFile(FileDialog.Kind kind) {}

  static void install(JavalinConfig cfg) {
    cfg.routes.post(PATH, FileChoicesHandler::ask);
    cfg.routes.get(ONE_PATH, FileChoicesHandler::get);
    cfg.routes.post(CANCEL_PATH, FileChoicesHandler::cancel);
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "askForFile",
      summary = "Standalone: show the system's dialog for a book's file or a folder",
      description =
          "Answers at once, with state ASKING: read the choice again until that changes. One dialog"
              + " is open at a time, and a new one replaces the last choice. Not on a server (404"
              + " NOT_FOUND). Errors: 400 BAD_REQUEST (field), 409 FILE_DIALOG_OPEN, 503"
              + " SHUTTING_DOWN.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = AskForFile.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = FileChoice.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "503",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void ask(Context ctx) {
    FileDialog.Kind kind = KINDS.get(RequestBody.read(ctx, Set.of(KIND)).requiredString(KIND));
    if (kind == null) {
      throw RequestBody.badRequest(KIND);
    }
    ctx.status(201).json(choices(ctx).ask(kind));
  }

  @OpenApi(
      path = ONE_PATH,
      methods = HttpMethod.GET,
      operationId = "getFileChoice",
      summary = "Standalone: what became of the dialog, and the folder chosen",
      description =
          "Never the name of a file. Errors: 404 NOT_FOUND: another dialog was shown since, or the"
              + " choice was used.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = FileChoice.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    ctx.json(choices(ctx).view(ctx.pathParam(ID)));
  }

  @OpenApi(
      path = CANCEL_PATH,
      methods = HttpMethod.POST,
      operationId = "cancelFileChoice",
      summary = "Standalone: close the dialog, as if the user had cancelled it",
      description = "Answered already: nothing changes. Errors: 404 NOT_FOUND.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void cancel(Context ctx) {
    choices(ctx).cancel(ctx.pathParam(ID));
    ctx.status(204);
  }

  private static FileChoices choices(Context ctx) {
    return ctx.appData(ServerApp.BOOKS).choices();
  }
}
