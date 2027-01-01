-- V16: Money's own id for the file a book was imported from (docs/schema-design.md, section 3.1 and decision D15).
-- mny_identity (V4) hashes the salt in the Money file's header, which Money can replace when the user only edits and
-- closes the file. This is staging's meta.source_file_id, a SHA-256 in lowercase hex of the id Money keeps inside the
-- file, which stays. Sensitive, as mny_identity is: never logged or returned (docs/privacy-and-logging.md).
--
-- Null until the book's next Money import, and for a Money file that has no such id.

ALTER TABLE book ADD COLUMN mny_file_identity TEXT
  CHECK (length(mny_file_identity) = 64 AND ltrim(mny_file_identity, '0123456789abcdef') = '');
