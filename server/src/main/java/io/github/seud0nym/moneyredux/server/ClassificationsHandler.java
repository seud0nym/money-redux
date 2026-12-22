package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.IntegrityConstraintViolationException;

/**
 * {@code GET /api/classifications}: each classification with its values. A search keeps the values
 * whose path (names joined by a colon) contains the text, and the classifications that have any
 * left; a classification whose own name matches is kept with all its values.
 *
 * <p>{@code POST /api/classifications/{uid}/values} creates a value inline from entry. Names are
 * unique, ignoring case, among the values with the same parent in the classification.
 */
final class ClassificationsHandler {

  static final String PATH = "/api/classifications";
  static final String VALUES_PATH = "/api/classifications/{uid}/values";

  private static final Set<String> NEW_VALUE_FIELDS = Set.of("name", "parentUid");

  /** Bounds the walk up a value's parents; the schema refuses cycles, so this is never reached. */
  private static final int MAX_DEPTH = 64;

  private ClassificationsHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listClassifications",
      summary = "Classifications with their values; search them",
      tags = {"Classifications"},
      queryParams = {
        @OpenApiParam(name = "q", description = "Text to find in a classification or value name"),
        @OpenApiParam(
            name = "includeHidden",
            type = Boolean.class,
            description = "Include hidden values, default false")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ClassificationList.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void list(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    String q = Lists.query(ctx);
    String needle = q == null ? null : q.toLowerCase(Locale.ROOT);
    boolean includeHidden = Lists.includeHidden(ctx);

    List<Record> classes =
        dsl.select(CLASSIFICATION.ID, CLASSIFICATION.UID, CLASSIFICATION.NAME)
            .from(CLASSIFICATION)
            .orderBy(CLASSIFICATION.SORT_ORDER, CLASSIFICATION.NAME, CLASSIFICATION.ID)
            .fetch()
            .map(r -> (Record) r);
    List<Record> values =
        dsl.select(
                CLASSIFICATION_VALUE.ID,
                CLASSIFICATION_VALUE.UID,
                CLASSIFICATION_VALUE.CLASSIFICATION_ID,
                CLASSIFICATION_VALUE.PARENT_ID,
                CLASSIFICATION_VALUE.NAME,
                CLASSIFICATION_VALUE.IS_HIDDEN)
            .from(CLASSIFICATION_VALUE)
            .fetch()
            .map(r -> (Record) r);
    Map<Long, Record> byId = new HashMap<>();
    for (Record v : values) {
      byId.put(v.get(CLASSIFICATION_VALUE.ID), v);
    }
    Map<Long, List<ClassificationValueItem>> perClass = new HashMap<>();
    for (Record v : values) {
      if (!includeHidden && v.get(CLASSIFICATION_VALUE.IS_HIDDEN) == 1) {
        continue;
      }
      List<String> path = new ArrayList<>();
      Record cur = v;
      for (int i = 0; cur != null && i < MAX_DEPTH; i++) {
        path.add(0, cur.get(CLASSIFICATION_VALUE.NAME));
        Long parent = cur.get(CLASSIFICATION_VALUE.PARENT_ID);
        cur = parent == null ? null : byId.get(parent);
      }
      Long parentId = v.get(CLASSIFICATION_VALUE.PARENT_ID);
      perClass
          .computeIfAbsent(v.get(CLASSIFICATION_VALUE.CLASSIFICATION_ID), k -> new ArrayList<>())
          .add(
              new ClassificationValueItem(
                  v.get(CLASSIFICATION_VALUE.UID),
                  v.get(CLASSIFICATION_VALUE.NAME),
                  parentId == null ? null : byId.get(parentId).get(CLASSIFICATION_VALUE.UID),
                  path,
                  v.get(CLASSIFICATION_VALUE.IS_HIDDEN) == 1));
    }

    List<ClassificationItem> out = new ArrayList<>();
    for (Record c : classes) {
      List<ClassificationValueItem> mine =
          new ArrayList<>(perClass.getOrDefault(c.get(CLASSIFICATION.ID), List.of()));
      mine.sort(Comparator.comparing((ClassificationValueItem v) -> joined(v.path())));
      if (needle != null && !c.get(CLASSIFICATION.NAME).toLowerCase(Locale.ROOT).contains(needle)) {
        mine.removeIf(v -> !joined(v.path()).contains(needle));
        if (mine.isEmpty()) {
          continue;
        }
      }
      out.add(new ClassificationItem(c.get(CLASSIFICATION.UID), c.get(CLASSIFICATION.NAME), mine));
    }
    ctx.json(new ClassificationList(out));
  }

  @OpenApi(
      path = VALUES_PATH,
      methods = HttpMethod.POST,
      operationId = "createClassificationValue",
      summary = "Create a classification value, for inline entry",
      tags = {"Classifications"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      requestBody =
          @OpenApiRequestBody(content = {@OpenApiContent(from = NewClassificationValue.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = ClassificationValueItem.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void createValue(Context ctx) {
    RequestBody body = RequestBody.read(ctx, NEW_VALUE_FIELDS);
    NewClassificationValue in =
        new NewClassificationValue(body.optionalString("name"), body.optionalString("parentUid"));
    String name = Lists.name(in.name());
    String classificationUid = ctx.pathParam("uid");
    // One transaction, so that a re-import cannot remove a row between the reads and the insert.
    ClassificationValueItem out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> insert(tx.dsl(), classificationUid, name, in.parentUid()));
    ctx.status(HttpStatus.CREATED).json(out);
  }

  private static ClassificationValueItem insert(
      DSLContext dsl, String classificationUid, String name, String parentUid) {
    Long classificationId =
        dsl.select(CLASSIFICATION.ID)
            .from(CLASSIFICATION)
            .where(CLASSIFICATION.UID.eq(classificationUid))
            .fetchOne(CLASSIFICATION.ID);
    if (classificationId == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }

    Long parentId = null;
    List<String> path = new ArrayList<>();
    if (parentUid != null) {
      Record parent =
          dsl.select(
                  CLASSIFICATION_VALUE.ID,
                  CLASSIFICATION_VALUE.PARENT_ID,
                  CLASSIFICATION_VALUE.NAME)
              .from(CLASSIFICATION_VALUE)
              .where(
                  CLASSIFICATION_VALUE
                      .UID
                      .eq(parentUid)
                      .and(CLASSIFICATION_VALUE.CLASSIFICATION_ID.eq(classificationId)))
              .fetchOne();
      if (parent == null) {
        throw Lists.badRequest("parentUid");
      }
      parentId = parent.get(CLASSIFICATION_VALUE.ID);
      path.add(parent.get(CLASSIFICATION_VALUE.NAME));
      Long id = parent.get(CLASSIFICATION_VALUE.PARENT_ID);
      for (int i = 0; id != null && i < MAX_DEPTH; i++) {
        Record p =
            dsl.select(CLASSIFICATION_VALUE.PARENT_ID, CLASSIFICATION_VALUE.NAME)
                .from(CLASSIFICATION_VALUE)
                .where(CLASSIFICATION_VALUE.ID.eq(id))
                .fetchOne();
        path.add(0, p.get(CLASSIFICATION_VALUE.NAME));
        id = p.get(CLASSIFICATION_VALUE.PARENT_ID);
      }
    }
    path.add(name);

    Condition sameParent =
        parentId == null
            ? CLASSIFICATION_VALUE.PARENT_ID.isNull()
            : CLASSIFICATION_VALUE.PARENT_ID.eq(parentId);
    String uid = Uid.next();
    try {
      if (dsl.fetchExists(
          CLASSIFICATION_VALUE,
          sameParent
              .and(CLASSIFICATION_VALUE.CLASSIFICATION_ID.eq(classificationId))
              .and(CLASSIFICATION_VALUE.NAME.eq(name)))) {
        throw conflict();
      }
      dsl.insertInto(CLASSIFICATION_VALUE)
          .set(CLASSIFICATION_VALUE.UID, uid)
          .set(CLASSIFICATION_VALUE.CLASSIFICATION_ID, classificationId)
          .set(CLASSIFICATION_VALUE.PARENT_ID, parentId)
          .set(CLASSIFICATION_VALUE.NAME, name)
          .execute();
    } catch (IntegrityConstraintViolationException e) {
      // Two requests for the same name at once: the unique index decides.
      throw conflict();
    }
    return new ClassificationValueItem(uid, name, parentUid, path, false);
  }

  private static ApiException conflict() {
    return new ApiException(409, ErrorCode.CONFLICT, Map.of("field", "name"));
  }

  private static String joined(List<String> path) {
    return String.join(":", path).toLowerCase(Locale.ROOT);
  }
}
