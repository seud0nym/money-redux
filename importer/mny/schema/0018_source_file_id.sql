-- 0018_source_file_id.sql  --  applied after 0017
--
-- No table or column changes. From this version the extractor writes one more meta key:
--   source_file_id: the SHA-256, in lowercase hex, of Money's own id for the file (DHD.mguidFile, as text in upper
--   case). 0008's source_identity hashes the salt in the file's header, which Money can replace when the user only
--   edits and closes the file, so it cannot be the only way to know the file again (docs/money-notes.md). Absent when
--   the file has no such id. Like source_identity it is never logged (docs/privacy-and-logging.md).

PRAGMA user_version = 18;
