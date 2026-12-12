-- Test only (BookEncryptionTest): records the temp_store setting of the connection Flyway migrates with.
CREATE TABLE probe_temp_store (v INTEGER NOT NULL) STRICT;
INSERT INTO probe_temp_store (v) SELECT temp_store FROM pragma_temp_store();
