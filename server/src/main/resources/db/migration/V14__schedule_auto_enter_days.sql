-- V14: how many days before its due date an automatic bill is entered (docs/schema-design.md, section 3.6; issue #605).
-- Until V14 a book kept only whether a bill is entered automatically, and it was entered on its due date.
--
-- At most 31, Money's own limit. 0 is the due date itself, and the only value for a bill that is not entered automatically. Bills already in a book
-- get 0, as they were entered until now; importing the Money file again gives them Money's number.

ALTER TABLE schedule ADD COLUMN auto_enter_days INTEGER NOT NULL DEFAULT 0
  CHECK (auto_enter_days BETWEEN 0 AND 31 AND (auto_enter = 1 OR auto_enter_days = 0));
