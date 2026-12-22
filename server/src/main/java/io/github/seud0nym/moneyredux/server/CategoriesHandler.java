package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;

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
 * {@code GET /api/categories} (list and search, up to three levels) and {@code POST
 * /api/categories} (create inline from entry), {@code GET} and {@code PUT /api/categories/{uid}}
 * and {@code POST /api/categories/{uid}/move} and {@code /merge} (rules: {@link CategoryStore}). A
 * search matches the category's full path, names joined by a colon, so "food:gro" finds a category
 * named Groceries under Food.
 */
final class CategoriesHandler {

  private static final Set<String> NEW_CATEGORY_FIELDS = Set.of("name", "parentUid", "kind");

  static final String PATH = "/api/categories";
  static final String ITEM_PATH = "/api/categories/{uid}";
  static final String MERGE_PATH = "/api/categories/{uid}/merge";
  static final String MOVE_PATH = "/api/categories/{uid}/move";

  /** The deepest level: depth is 0 to 2. */
  private static final int MAX_DEPTH = 2;

  private CategoriesHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listCategories",
      summary = "List or search categories, every level, with their paths",
      tags = {"Categories"},
      queryParams = {
        @OpenApiParam(name = "q", description = "Text to find in the category's path"),
        @OpenApiParam(name = "kind", description = "income or expense"),
        @OpenApiParam(name = "limit", type = Integer.class, description = "1 to 200, default 50"),
        @OpenApiParam(
            name = "offset",
            type = Integer.class,
            description = "Matches to skip, default 0"),
        @OpenApiParam(
            name = "includeHidden",
            type = Boolean.class,
            description = "Include hidden categories, default false")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CategoryList.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void list(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    String q = Lists.query(ctx);
    int limit = Lists.limit(ctx);
    boolean includeHidden = Lists.includeHidden(ctx);
    int offset = Lists.offset(ctx);
    String kind = ctx.queryParam("kind");
    if (kind != null && !kind.equals("income") && !kind.equals("expense")) {
      throw Lists.badRequest("kind");
    }

    // Every category is read, because a path needs its ancestors, hidden or not. A book has
    // hundreds of categories, not millions.
    List<Record> rows =
        dsl.select(
                CATEGORY.ID,
                CATEGORY.UID,
                CATEGORY.PARENT_ID,
                CATEGORY.DEPTH,
                CATEGORY.KIND,
                CATEGORY.NAME,
                CATEGORY.IS_HIDDEN)
            .from(CATEGORY)
            .fetch()
            .map(r -> (Record) r);
    Map<Long, Record> byId = new HashMap<>();
    for (Record r : rows) {
      byId.put(r.get(CATEGORY.ID), r);
    }
    String needle = q == null ? null : q.toLowerCase(Locale.ROOT);
    List<CategoryItem> items = new ArrayList<>();
    for (Record r : rows) {
      if ((!includeHidden && r.get(CATEGORY.IS_HIDDEN) == 1)
          || (kind != null && !kind.equals(r.get(CATEGORY.KIND)))) {
        continue;
      }
      List<String> path = path(r, byId);
      if (needle != null && !joined(path).contains(needle)) {
        continue;
      }
      Long parentId = r.get(CATEGORY.PARENT_ID);
      items.add(
          new CategoryItem(
              r.get(CATEGORY.UID),
              r.get(CATEGORY.NAME),
              parentId == null ? null : byId.get(parentId).get(CATEGORY.UID),
              r.get(CATEGORY.DEPTH).intValue(),
              r.get(CATEGORY.KIND),
              path,
              r.get(CATEGORY.IS_HIDDEN) == 1));
    }
    Comparator<CategoryItem> byPath =
        Comparator.comparing((CategoryItem c) -> joined(c.path()))
            .thenComparing(CategoryItem::kind);
    items.sort(
        needle == null
            ? byPath
            : Comparator.comparing(
                    (CategoryItem c) ->
                        c.name().toLowerCase(Locale.ROOT).startsWith(needle) ? 0 : 1)
                .thenComparing(c -> c.name().toLowerCase(Locale.ROOT))
                .thenComparing(byPath));
    int from = Math.min(offset, items.size());
    int to = from + Math.min(limit, items.size() - from);
    ctx.json(new CategoryList(items.subList(from, to)));
  }

  private static String joined(List<String> path) {
    return String.join(":", path).toLowerCase(Locale.ROOT);
  }

  private static List<String> path(Record r, Map<Long, Record> byId) {
    List<String> names = new ArrayList<>();
    Record cur = r;
    // Depth is at most 2, so this stops; the bound also stops a corrupt cycle.
    for (int i = 0; cur != null && i <= MAX_DEPTH; i++) {
      names.add(0, cur.get(CATEGORY.NAME));
      Long parent = cur.get(CATEGORY.PARENT_ID);
      cur = parent == null ? null : byId.get(parent);
    }
    return names;
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "createCategory",
      summary = "Create a category, for inline entry",
      tags = {"Categories"},
      requestBody = @OpenApiRequestBody(content = {@OpenApiContent(from = NewCategory.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = CategoryItem.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    RequestBody body = RequestBody.read(ctx, NEW_CATEGORY_FIELDS);
    NewCategory in =
        new NewCategory(
            body.optionalString("name"),
            body.optionalString("parentUid"),
            body.optionalString("kind"));
    String name = Lists.name(in.name());
    if (in.kind() != null && !in.kind().equals("income") && !in.kind().equals("expense")) {
      throw Lists.badRequest("kind");
    }

    Long parentId = null;
    List<String> path = new ArrayList<>();
    int depth = 0;
    String kind = in.kind();
    if (in.parentUid() != null) {
      Record parent =
          dsl.select(CATEGORY.ID, CATEGORY.DEPTH, CATEGORY.KIND, CATEGORY.PARENT_ID, CATEGORY.NAME)
              .from(CATEGORY)
              .where(CATEGORY.UID.eq(in.parentUid()))
              .fetchOne();
      if (parent == null) {
        throw Lists.badRequest("parentUid");
      }
      depth = parent.get(CATEGORY.DEPTH).intValue() + 1;
      if (depth > MAX_DEPTH) {
        // Three levels at most.
        throw Lists.badRequest("parentUid");
      }
      if (kind != null && !kind.equals(parent.get(CATEGORY.KIND))) {
        throw Lists.badRequest("kind");
      }
      kind = parent.get(CATEGORY.KIND);
      parentId = parent.get(CATEGORY.ID);
      path.add(parent.get(CATEGORY.NAME));
      for (Long id = parent.get(CATEGORY.PARENT_ID); id != null; ) {
        Record p =
            dsl.select(CATEGORY.PARENT_ID, CATEGORY.NAME)
                .from(CATEGORY)
                .where(CATEGORY.ID.eq(id))
                .fetchOne();
        path.add(0, p.get(CATEGORY.NAME));
        id = p.get(CATEGORY.PARENT_ID);
      }
    } else if (kind == null) {
      throw Lists.badRequest("kind");
    }
    path.add(name);

    Condition sameParent =
        parentId == null
            ? CATEGORY.PARENT_ID.isNull().and(CATEGORY.KIND.eq(kind))
            : CATEGORY.PARENT_ID.eq(parentId);
    String uid = Uid.next();
    try {
      if (dsl.fetchExists(CATEGORY, sameParent.and(CATEGORY.NAME.eq(name)))) {
        throw conflict();
      }
      dsl.insertInto(CATEGORY)
          .set(CATEGORY.UID, uid)
          .set(CATEGORY.PARENT_ID, parentId)
          .set(CATEGORY.DEPTH, (long) depth)
          .set(CATEGORY.KIND, kind)
          .set(CATEGORY.NAME, name)
          .execute();
    } catch (IntegrityConstraintViolationException e) {
      // Two requests for the same name at once: the unique index decides.
      throw conflict();
    }
    ctx.status(HttpStatus.CREATED)
        .json(new CategoryItem(uid, name, in.parentUid(), depth, kind, path, false));
  }

  private static ApiException conflict() {
    return new ApiException(409, ErrorCode.CONFLICT, Map.of("field", "name"));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getCategory",
      summary = "One category, with the version an edit or merge sends back",
      tags = {"Categories"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CategoryDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new CategoryStore(tx.dsl()).detail(uid)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateCategory",
      summary = "Rename a category, or hide or unhide it",
      tags = {"Categories"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE")
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = CategoryInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CategoryDetail.class)}),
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
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void update(Context ctx) {
    CategoryInput in = CategoryStore.parse(ctx);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    CategoryDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  CategoryStore store = new CategoryStore(tx.dsl());
                  store.update(uid, version, in);
                  return store.detail(uid);
                });
    ServerApp.changed(ctx, ChangeMessage.CATEGORY, uid, ChangeMessage.UPDATED);
    ctx.json(out);
  }

  @OpenApi(
      path = MOVE_PATH,
      methods = HttpMethod.POST,
      operationId = "moveCategory",
      summary = "Move a category, with its subcategories, under another parent or to the top level",
      tags = {"Categories"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE")
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = MoveInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CategoryDetail.class)}),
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
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void move(Context ctx) {
    RequestBody body = RequestBody.read(ctx, MoveInput.FIELDS);
    // Required, though it may be null: an empty body must not move to the top level.
    if (!body.has("parentUid")) {
      throw RequestBody.badRequest("parentUid");
    }
    String parentUid = body.optionalString("parentUid");
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    CategoryDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  CategoryStore store = new CategoryStore(tx.dsl());
                  store.move(uid, version, parentUid);
                  return store.detail(uid);
                });
    ServerApp.changed(ctx, ChangeMessage.CATEGORY, uid, ChangeMessage.UPDATED);
    ctx.json(out);
  }

  @OpenApi(
      path = MERGE_PATH,
      methods = HttpMethod.POST,
      operationId = "mergeCategory",
      summary = "Merge this category into another: its references move, then it is deleted",
      tags = {"Categories"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read of the category merged away")
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = MergeInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CategoryDetail.class)}),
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
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void merge(Context ctx) {
    String intoUid = RequestBody.read(ctx, MergeInput.FIELDS).requiredString("intoUid");
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    CategoryDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  CategoryStore store = new CategoryStore(tx.dsl());
                  store.merge(uid, version, intoUid);
                  return store.detail(intoUid);
                });
    ServerApp.changed(ctx, ChangeMessage.CATEGORY, uid, ChangeMessage.DELETED);
    ServerApp.changed(ctx, ChangeMessage.CATEGORY, intoUid, ChangeMessage.UPDATED);
    ctx.json(out);
  }
}
