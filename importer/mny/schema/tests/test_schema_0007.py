"""Schema tests for schema/0007_payees_classifications.sql (applied on top of 0001 to 0006).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0007.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("INSERT INTO payee (id, name) VALUES (7, 'CANARY Payee')")
    db.execute("INSERT INTO classification (id, name, src_fld, slot, src_ctid) VALUES (0, 'CANARY Cat', 5, NULL, 0)")
    db.execute("INSERT INTO classification (id, name, src_fld, slot, src_ctid) VALUES (1, 'CANARY One', -1, 1, 1)")
    db.execute("INSERT INTO classification (id, name, src_fld, slot, src_ctid) VALUES (2, 'CANARY Two', -1, 2, 2)")
    db.execute("INSERT INTO classification_value (id, classification_id, name) VALUES (274, 1, 'CANARY Top')")
    db.execute("INSERT INTO classification_value (id, classification_id, name, parent_id)"
               " VALUES (275, 1, 'CANARY Sub', 274)")
    db.execute("INSERT INTO classification_value (id, classification_id, name) VALUES (276, 2, 'CANARY Class')")
    db.execute("INSERT INTO classification_value (id, classification_id, name) VALUES (278, NULL, 'CANARY Unknown')")
    db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (1, 'CANARY Cheque', 'bank', '2001-01-01')")
    db.execute("INSERT INTO txn (id, account_id, posted_on, amount_cents) VALUES (10, 1, '2001-02-03', -100)")
    db.execute("INSERT INTO txn_split (txn_id, split_no, amount_cents) VALUES (10, 0, -100)")
    return db


def rejects(db, sql):
    try:
        db.execute(sql)
    except sqlite3.IntegrityError:
        return True
    return False


def chk(db):
    return db.execute("SELECT level, txn_id, split_no, slot, value_id FROM v_chk_classification_slots").fetchall()


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 7


def test_payee_parent_and_hidden():
    db = connect()
    assert db.execute("SELECT parent_id, is_hidden FROM payee WHERE id = 7").fetchone() == (None, 0)
    db.execute("INSERT INTO payee (id, name, parent_id, is_hidden) VALUES (47, 'CANARY Alias', 7, 1)")
    assert rejects(db, "INSERT INTO payee (id, name, parent_id) VALUES (48, 'CANARY X', 99)"), "unknown parent"
    assert rejects(db, "INSERT INTO payee (id, name, parent_id) VALUES (49, 'CANARY Y', 49)"), "own parent"
    assert rejects(db, "INSERT INTO payee (id, name, is_hidden) VALUES (50, 'CANARY Z', 2)"), "flag is 0 or 1"
    db.execute("DELETE FROM payee WHERE id = 7")
    assert db.execute("SELECT parent_id FROM payee WHERE id = 47").fetchone() == (None,), "parent delete sets null"


def test_payee_parent_index():
    names = [r[1] for r in connect().execute("PRAGMA index_list(payee)")]
    assert "ix_payee_parent" in names


def test_classification_slot():
    db = connect()
    assert rejects(db, "INSERT INTO classification (id, name, slot) VALUES (3, 'CANARY Three', 3)"), "slot 1 or 2"
    assert rejects(db, "INSERT INTO classification (id, name, slot) VALUES (3, 'CANARY Three', 1)"), "slot unique"
    db.execute("INSERT INTO classification (id, name, slot) VALUES (3, 'CANARY Three', NULL)")
    db.execute("INSERT INTO classification (id, name, slot) VALUES (4, 'CANARY Four', NULL)")


def test_value_parent():
    db = connect()
    assert rejects(db, "INSERT INTO classification_value (id, classification_id, name, parent_id)"
                       " VALUES (279, 1, 'CANARY X', 999)"), "unknown parent"
    assert rejects(db, "INSERT INTO classification_value (id, classification_id, name, parent_id)"
                       " VALUES (279, 1, 'CANARY X', 279)"), "own parent"
    db.execute("DELETE FROM classification_value WHERE id = 274")
    assert db.execute("SELECT parent_id FROM classification_value WHERE id = 275").fetchone() == (None,)


def test_check_passes_on_matching_slots():
    db = connect()
    db.execute("INSERT INTO txn_classification (txn_id, slot, value_id) VALUES (10, 1, 275)")
    db.execute("INSERT INTO txn_classification (txn_id, slot, value_id) VALUES (10, 2, 276)")
    db.execute("INSERT INTO txn_split_classification (txn_id, split_no, slot, value_id) VALUES (10, 0, 1, 274)")
    assert chk(db) == []


def test_check_allows_unknown_classification_in_either_slot():
    db = connect()
    db.execute("INSERT INTO txn_classification (txn_id, slot, value_id) VALUES (10, 2, 278)")
    db.execute("INSERT INTO txn_split_classification (txn_id, split_no, slot, value_id) VALUES (10, 0, 1, 278)")
    assert chk(db) == []


def test_check_finds_wrong_slot():
    db = connect()
    db.execute("INSERT INTO txn_classification (txn_id, slot, value_id) VALUES (10, 2, 274)")
    db.execute("INSERT INTO txn_split_classification (txn_id, split_no, slot, value_id) VALUES (10, 0, 1, 276)")
    assert sorted(chk(db)) == [("split", 10, 0, 1, 276), ("txn", 10, None, 2, 274)]


def test_check_finds_value_of_category_dimension():
    db = connect()
    db.execute("INSERT INTO classification_value (id, classification_id, name) VALUES (280, 0, 'CANARY Odd')")
    db.execute("INSERT INTO txn_classification (txn_id, slot, value_id) VALUES (10, 1, 280)")
    assert chk(db) == [("txn", 10, None, 1, 280)], "a classification with no slot is in neither"


def test_check_finds_parent_in_other_classification():
    db = connect()
    db.execute("INSERT INTO classification_value (id, classification_id, name, parent_id)"
               " VALUES (281, 2, 'CANARY Cross', 274)")
    assert chk(db) == [("parent", None, None, None, 281)]


if __name__ == "__main__":
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_")]
    failed = 0
    for t in tests:
        try:
            t()
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, e)
    print(f"{len(tests) - failed}/{len(tests)}")
    sys.exit(1 if failed else 0)
