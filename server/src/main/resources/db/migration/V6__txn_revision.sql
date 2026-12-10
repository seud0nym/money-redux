-- V6: a transaction's revision, its version for optimistic concurrency (docs/schema-design.md, section 3.4; issue
-- #147). Until V6 the version was updated_at_ms, which mixed two meanings: "this row's data changed" (what a
-- re-import uses to find edits made in the app) and "an editor holding the old version must be refused" (which
-- also has to move when only the lines change, or when the other side of a transfer changes). The revision carries
-- the second; updated_at_ms again carries only the first.
--
-- Any update of a row's data moves its revision by one, as well as its updated_at_ms. An update that moves only the
-- revision (a writer marking a transaction changed because its lines or a transfer's other side changed) stamps
-- nothing. A row inserted with its stamps left at 0 starts at revision 0: the insert trigger's own stamp does not count
-- as a change (OLD.updated_at_ms is still 0 then). Any later update, even in the same import (a schedule link), moves it.

ALTER TABLE txn ADD COLUMN revision INTEGER NOT NULL DEFAULT 0 CHECK (revision >= 0);

DROP TRIGGER txn_updated;

CREATE TRIGGER txn_updated AFTER UPDATE ON txn
WHEN NEW.revision IS OLD.revision AND OLD.updated_at_ms != 0
BEGIN
  UPDATE txn
    SET revision = OLD.revision + 1,
      updated_at_ms = CASE
        WHEN NEW.updated_at_ms IS OLD.updated_at_ms
          THEN max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
        ELSE NEW.updated_at_ms
      END
    WHERE id = NEW.id;
END;
