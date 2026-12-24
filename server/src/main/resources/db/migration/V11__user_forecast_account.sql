-- V11: the accounts each user picked for the forecast (docs/schema-design.md, section 3.1; issue #351). Until V11 the
-- choice was kept in the browser, so it did not follow the user to another device.
--
-- One row per account picked. A user with no row has the default set: every open account included in forecasts. A
-- closed account keeps its row, so it is back in the choice if it is reopened; the forecast leaves it out until then, and
-- a choice whose accounts have all closed is not the default set. The next pick replaces the whole choice as the user saw it, so it drops the rows of closed accounts too.
-- The row says nothing about the account itself, so it never keeps one from being deleted (CASCADE), and a Money
-- re-import does not count it as a use of the account (Reimport.referenced).
--
-- The two ids are the row's sync key (deleted_row.row_key ["<user uid>","<account uid>"]), so they cannot be updated: a
-- change is a delete and an insert. A row deleted by CASCADE with its user or account leaves no tombstone of its own:
-- the parent's covers it.

CREATE TABLE user_forecast_account (
  user_id INTEGER NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
  account_id INTEGER NOT NULL REFERENCES account (id) ON DELETE CASCADE,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, account_id)
) STRICT, WITHOUT ROWID;

CREATE INDEX user_forecast_account_account ON user_forecast_account (account_id);

CREATE TRIGGER user_forecast_account_inserted AFTER INSERT ON user_forecast_account
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE user_forecast_account
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE user_id = NEW.user_id AND account_id = NEW.account_id;
END;

CREATE TRIGGER user_forecast_account_updated AFTER UPDATE ON user_forecast_account
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE user_forecast_account
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE user_id = NEW.user_id AND account_id = NEW.account_id;
END;

CREATE TRIGGER user_forecast_account_key_unchanged BEFORE UPDATE OF user_id, account_id ON user_forecast_account
WHEN NEW.user_id IS NOT OLD.user_id OR NEW.account_id IS NOT OLD.account_id
BEGIN
  SELECT RAISE(ABORT, 'user forecast account key cannot change');
END;

CREATE TRIGGER user_forecast_account_deleted AFTER DELETE ON user_forecast_account
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'user_forecast_account', json_array(u.uid, a.uid), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM app_user u, account a
    WHERE u.id = OLD.user_id AND a.id = OLD.account_id;
END;
