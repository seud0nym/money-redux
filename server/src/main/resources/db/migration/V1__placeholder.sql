-- Placeholder so Flyway and the jOOQ generator have something to run until the data-model stream's V1 lands
-- (issue #19). Books made with this build are throwaway: the real V1 replaces this file, so they cannot be
-- carried forward.
CREATE TABLE placeholder (
  id INTEGER PRIMARY KEY
) STRICT;
