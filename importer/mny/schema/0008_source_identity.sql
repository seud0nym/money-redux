-- 0008_source_identity.sql  --  applied after 0007
--
-- No table or column changes. From this version the extractor writes one more meta key:
--   source_identity: the SHA-256, in lowercase hex, of the 4-byte MSISAM salt at header offset 0x72 of the Money
--   file. It differs between files (docs/money-notes.md) and is assumed (not yet verified) to stay the same when
--   Money saves the file, so a consumer can tell a re-import of the same file from another file. It is not the file's name or path and holds no
--   financial data, but the hash does not hide the salt (2^32 values), so it is never logged
--   (docs/privacy-and-logging.md).
-- A Money file too short to hold the salt does not open, so a staging file of this version always has the key.

PRAGMA user_version = 8;
