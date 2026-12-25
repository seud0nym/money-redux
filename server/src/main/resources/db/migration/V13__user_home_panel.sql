-- V13: each user's Home page panels (docs/schema-design.md, section 3.1; issue #391). Until V13 the choice was kept in
-- the browser, so it did not follow the user to another device.
--
-- One row per panel the user has arranged: where it comes, and whether it is collapsed or hidden. A user with no row has
-- the default: every panel open, in the page's own order. The panel is the web page's id for it, not a reference to
-- anything here: the server keeps ids it does not know, and the page ignores a panel that no longer exists and shows
-- one with no row.
--
-- (user_id, panel) is the row's sync key (deleted_row.row_key ["<user uid>","<panel>"]), so it cannot be updated: a
-- change is a delete and an insert. A row deleted by CASCADE with its user leaves no tombstone of its own.

CREATE TABLE user_home_panel (
  user_id INTEGER NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
  panel TEXT NOT NULL CHECK (
    length(panel) BETWEEN 1 AND 40 AND substr(panel, 1, 1) BETWEEN 'a' AND 'z'
    AND trim(panel, 'abcdefghijklmnopqrstuvwxyz0123456789-') = ''
  ),
  sort_order INTEGER NOT NULL CHECK (sort_order >= 0),
  is_collapsed INTEGER NOT NULL CHECK (is_collapsed IN (0, 1)),
  is_hidden INTEGER NOT NULL CHECK (is_hidden IN (0, 1)),
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, panel)
) STRICT, WITHOUT ROWID;

CREATE TRIGGER user_home_panel_inserted AFTER INSERT ON user_home_panel
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE user_home_panel
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE user_id = NEW.user_id AND panel = NEW.panel;
END;

CREATE TRIGGER user_home_panel_updated AFTER UPDATE ON user_home_panel
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE user_home_panel
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE user_id = NEW.user_id AND panel = NEW.panel;
END;

CREATE TRIGGER user_home_panel_key_unchanged BEFORE UPDATE OF user_id, panel ON user_home_panel
WHEN NEW.user_id IS NOT OLD.user_id OR NEW.panel IS NOT OLD.panel
BEGIN
  SELECT RAISE(ABORT, 'user home panel key cannot change');
END;

CREATE TRIGGER user_home_panel_deleted AFTER DELETE ON user_home_panel
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'user_home_panel', json_array(u.uid, OLD.panel), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM app_user u
    WHERE u.id = OLD.user_id;
END;
