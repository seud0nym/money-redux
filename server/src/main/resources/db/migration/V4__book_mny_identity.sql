-- V4: the identity of the Money file a book was imported from (docs/schema-design.md, section 3.1 and decision
-- D15). A re-import must come from the same Money file: rows are matched by Money id alone, and another file's ids
-- would match the wrong rows. The identity is staging's meta.source_identity, a SHA-256 in lowercase hex of the
-- file's MSISAM salt: never the file's name or path. The hash does not hide the salt, so it is a sensitive column:
-- never logged or returned (docs/privacy-and-logging.md).
--
-- Null until a book's first Money import.

ALTER TABLE book ADD COLUMN mny_identity TEXT
  CHECK (length(mny_identity) = 64 AND ltrim(mny_identity, '0123456789abcdef') = '');
