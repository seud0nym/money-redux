package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * {@code GET /api/classifications}: each classification with its values. A search keeps the values
 * whose path (names joined by a colon) contains the text, and the classifications that have any
 * left; a classification whose own name matches is kept with all its values.
 */
final class ClassificationsHandler {

  static final String PATH = "/api/classifications";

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
    DSLContext dsl = ctx.appData(ServerApp.DSL);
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

  private static String joined(List<String> path) {
    return String.join(":", path).toLowerCase(Locale.ROOT);
  }
}
