package io.github.seud0nym.moneyredux.server;

import java.util.ArrayList;
import java.util.List;
import org.jooq.DSLContext;

/** Payee and category tidying as the API does it, for tests in other packages. */
public final class Tidying {

  private final DSLContext dsl;

  public Tidying(DSLContext dsl) {
    this.dsl = dsl;
  }

  public void mergePayee(String uid, String intoUid) {
    PayeeStore store = new PayeeStore(dsl);
    store.merge(uid, store.detail(uid).version(), intoUid);
  }

  /** Renames and hides the payee, and adds an alias to those it has. */
  public void editPayee(String uid, String name, boolean hidden, String matchType, String pattern) {
    PayeeStore store = new PayeeStore(dsl);
    PayeeDetail d = store.detail(uid);
    List<PayeeAliasItem> aliases = new ArrayList<>(d.aliases());
    aliases.add(new PayeeAliasItem(matchType, pattern, 0));
    store.update(
        uid,
        d.version(),
        new PayeeInput(name, hidden, d.defaultCategoryUid(), "CANARY_APP_NOTE", aliases));
  }

  public void mergeCategory(String uid, String intoUid) {
    CategoryStore store = new CategoryStore(dsl);
    store.merge(uid, store.detail(uid).version(), intoUid);
  }

  public void editCategory(String uid, String name, boolean hidden) {
    CategoryStore store = new CategoryStore(dsl);
    store.update(uid, store.detail(uid).version(), new CategoryInput(name, hidden));
  }

  public void moveCategory(String uid, String parentUid) {
    CategoryStore store = new CategoryStore(dsl);
    store.move(uid, store.detail(uid).version(), parentUid);
  }
}
