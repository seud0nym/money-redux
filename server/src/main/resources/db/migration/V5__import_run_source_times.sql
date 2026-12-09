-- V5: when each import's source was saved and extracted (docs/schema-design.md, section 3.1 and decision D15b).
-- A re-import of a Money file refuses a snapshot saved earlier than the last done import's, unless the user
-- confirms it: the identity (V4) says which file a staging file came from, not which version of it.
--
-- Epoch milliseconds. For a Money import: staging's meta.source_mtime (the file's modification time, which the
-- server sets on its copy of the upload from the browser's File.lastModified) and meta.extracted_at. Null for runs
-- before V5 and for sources that give none.

ALTER TABLE import_run ADD COLUMN source_saved_at_ms INTEGER CHECK (source_saved_at_ms >= 0);
ALTER TABLE import_run ADD COLUMN source_extracted_at_ms INTEGER CHECK (source_extracted_at_ms >= 0);
