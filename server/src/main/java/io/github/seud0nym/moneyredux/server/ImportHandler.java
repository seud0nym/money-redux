package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.imports.MarkerAccount;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiContentProperty;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * {@code GET /api/import}: the marker account to add in Money, and where the import stands. {@code
 * POST /api/import}: takes an uploaded Money file and starts importing it in the background;
 * progress goes to every window over the WebSocket as {@code {"type":"import","status":...}}.
 *
 * <p>The upload is multipart, which a web page on another site can send without a CORS preflight,
 * so it must carry the header {@link #REQUEST_HEADER}: a custom header makes a cross-site request
 * preflighted, which this server never allows. The file's name is never read.
 */
final class ImportHandler {

  static final String PATH = "/api/import";

  /** Required on the upload, with any non-empty value. */
  static final String REQUEST_HEADER = "X-MoneyRedux-Request";

  static final String FILE_PART = "file";
  static final String PASSWORD_PART = "password";
  static final String OWN_FILE_PART = "confirmOwnFile";
  static final String OLDER_PART = "confirmOlder";
  static final String LAST_MODIFIED_PART = "lastModified";

  /** The WebSocket message type that carries an {@link ImportStatus}. */
  static final String WS_TYPE = "import";

  private ImportHandler() {}

  /** What {@code GET /api/import} returns. */
  public record ImportInfo(MarkerAccount marker, ImportStatus status) {}

  /** What goes over the WebSocket. */
  public record ImportMessage(String type, ImportStatus status) {
    static ImportMessage of(ImportStatus status) {
      return new ImportMessage(WS_TYPE, status);
    }
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getImport",
      summary = "The marker account to add in Money, and the state of the import",
      tags = {"Import"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ImportInfo.class)})
      })
  static void info(Context ctx) {
    ImportService imports = ctx.appData(ServerApp.IMPORTS);
    ctx.json(new ImportInfo(MarkerAccount.standard(), imports.status()));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "startImport",
      summary = "Import an uploaded Money file in the background",
      description =
          "Multipart: part file (the .mny); part lastModified, required (when the file was last"
              + " saved, epoch milliseconds, as the browser's File.lastModified); optional part"
              + " password; optional part confirmOwnFile (true to confirm the file is the book's own"
              + " Money file); optional part confirmOlder (true to import a snapshot saved earlier"
              + " than the last import's). Header X-MoneyRedux-Request is required.",
      tags = {"Import"},
      requestBody =
          @OpenApiRequestBody(
              content = {
                @OpenApiContent(
                    mimeType = "multipart/form-data",
                    properties = {
                      @OpenApiContentProperty(name = "file", type = "string", format = "binary"),
                      @OpenApiContentProperty(
                          name = "lastModified",
                          type = "integer",
                          format = "int64"),
                      @OpenApiContentProperty(name = "password", type = "string"),
                      @OpenApiContentProperty(name = "confirmOwnFile", type = "string"),
                      @OpenApiContentProperty(name = "confirmOlder", type = "string")
                    })
              }),
      responses = {
        @OpenApiResponse(
            status = "202",
            content = {@OpenApiContent(from = ImportStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void start(Context ctx) {
    String marker = ctx.header(REQUEST_HEADER);
    if (marker == null || marker.isBlank()) {
      throw RequestBody.badRequest("header");
    }
    UploadedFile upload = ctx.uploadedFile(FILE_PART);
    if (upload == null) {
      throw RequestBody.badRequest(FILE_PART);
    }
    String password = ctx.formParam(PASSWORD_PART);
    long savedAtMs = lastModified(ctx.formParam(LAST_MODIFIED_PART));
    var confirmed =
        new MnyImport.Confirmed(
            "true".equals(ctx.formParam(OWN_FILE_PART)), "true".equals(ctx.formParam(OLDER_PART)));
    ImportService imports = ctx.appData(ServerApp.IMPORTS);
    ImportStatus status;
    try (InputStream in = upload.content()) {
      status =
          imports.start(
              in, savedAtMs, password == null || password.isEmpty() ? null : password, confirmed);
    } catch (IOException e) {
      throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
    }
    ctx.status(202).json(status);
  }

  /**
   * The file's saved time from the {@code lastModified} part: decimal epoch milliseconds, above 0.
   *
   * @throws ApiException 400 when it is missing or not such a number
   */
  private static long lastModified(String value) {
    if (value != null && value.matches("[0-9]{1,18}")) {
      long ms = Long.parseLong(value);
      if (ms > 0) {
        return ms;
      }
    }
    throw RequestBody.badRequest(LAST_MODIFIED_PART);
  }
}
