-- V7: the account group each account kind defaults to (docs/schema-design.md, section 3.2 and decision D16; issue
-- #55). Until V7 the mapping lived only in the seed file and was handed to the code making the book, so a later
-- Money re-import, or a new account, had no stored default to file an account under.
--
-- One row per kind at most (the kind is the key); a kind with no row has no default, and an account of that kind
-- with no group shows under a heading for its kind. Deleting a group deletes its defaults (CASCADE): a row exists
-- only to name a group, so a row with no group would be a second way to say "no default". Renaming a group keeps
-- them (the link is the group's id).
--
-- The kind is the row's sync key (deleted_row.row_key ["<kind>"]), so it cannot be updated: a change is a delete and
-- an insert. A row deleted by CASCADE with its group leaves no tombstone of its own: the group's covers it.

CREATE TABLE account_kind_default (
  kind TEXT NOT NULL PRIMARY KEY
    CHECK (kind IN ('bank', 'credit_card', 'cash', 'asset', 'liability', 'loan', 'investment')),
  account_group_id INTEGER NOT NULL REFERENCES account_group (id) ON DELETE CASCADE,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX account_kind_default_group ON account_kind_default (account_group_id);

CREATE TRIGGER account_kind_default_inserted AFTER INSERT ON account_kind_default
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE account_kind_default
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE kind = NEW.kind;
END;

CREATE TRIGGER account_kind_default_updated AFTER UPDATE ON account_kind_default
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE account_kind_default
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE kind = NEW.kind;
END;

CREATE TRIGGER account_kind_default_key_unchanged BEFORE UPDATE OF kind ON account_kind_default
WHEN NEW.kind IS NOT OLD.kind
BEGIN
  SELECT RAISE(ABORT, 'account kind default key cannot change');
END;

CREATE TRIGGER account_kind_default_deleted AFTER DELETE ON account_kind_default
WHEN EXISTS (SELECT 1 FROM account_group g WHERE g.id = OLD.account_group_id)
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('account_kind_default', json_array(OLD.kind), CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;
