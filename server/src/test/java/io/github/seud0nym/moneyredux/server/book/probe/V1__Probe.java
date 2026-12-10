package io.github.seud0nym.moneyredux.server.book.probe;

import java.sql.Statement;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * A test migration that makes one table, then runs {@link #during}: lets a test act on, or look at,
 * the folder while a book is being created.
 */
public class V1__Probe extends BaseJavaMigration {

  /** Run in the middle of the migration. A test that sets it puts back the no-op when done. */
  public static volatile Runnable during = () -> {};

  @Override
  public void migrate(Context context) throws Exception {
    try (Statement st = context.getConnection().createStatement()) {
      st.execute("create table probe (n integer) strict");
      st.execute("insert into probe values (1)");
    }
    during.run();
  }
}
