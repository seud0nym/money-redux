"""Schema tests for schema/0006_institutions.sql (applied on top of 0001 to 0005).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0006.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("INSERT INTO institution (id, name) VALUES (1, 'CANARY Bank One')")
    db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (1, 'CANARY Cheque', 'bank', '2001-01-01')")
    db.execute("INSERT INTO account (id, name, kind, opened_on) VALUES (2, 'CANARY Card', 'credit_card', '2001-01-01')")
    return db


def rejects(db, sql):
    try:
        db.execute(sql)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 6


def test_institution():
    db = connect()
    assert db.execute("SELECT name, notes, is_hidden FROM institution WHERE id = 1").fetchone() == \
        ("CANARY Bank One", None, 0)
    assert rejects(db, "INSERT INTO institution (id, name) VALUES (2, 'canary bank one')"), "name unique ignoring case"
    assert rejects(db, "INSERT INTO institution (id, name, is_hidden) VALUES (2, 'CANARY Two', 2)"), "flag is 0 or 1"
    assert rejects(db, "INSERT INTO institution (id, name) VALUES (2, NULL)"), "name required"
    db.execute("INSERT INTO institution (id, name, notes, is_hidden) VALUES (2, 'CANARY Two', 'CANARY note', 1)")


def test_account_institution_fk():
    db = connect()
    db.execute("UPDATE account SET institution_id = 1 WHERE id = 1")
    assert rejects(db, "UPDATE account SET institution_id = 99 WHERE id = 2"), "unknown institution"
    db.execute("DELETE FROM institution WHERE id = 1")
    assert db.execute("SELECT institution_id FROM account WHERE id = 1").fetchone() == (None,)
    assert db.execute("SELECT COUNT(*) FROM account").fetchone()[0] == 2, "accounts survive"


def test_institution_index():
    db = connect()
    names = [r[1] for r in db.execute("PRAGMA index_list(account)")]
    assert "ix_account_institution" in names


def test_favourite():
    db = connect()
    assert db.execute("SELECT is_favourite FROM account WHERE id = 1").fetchone() == (0,)
    db.execute("UPDATE account SET is_favourite = 1 WHERE id = 1")
    assert rejects(db, "UPDATE account SET is_favourite = 2 WHERE id = 1"), "flag is 0 or 1"
    assert rejects(db, "UPDATE account SET is_favourite = NULL WHERE id = 1"), "not null"


def test_credit_limit():
    db = connect()
    db.execute("UPDATE account SET credit_limit_cents = 150000 WHERE id = 2")
    db.execute("UPDATE account SET credit_limit_cents = 0 WHERE id = 2")
    db.execute("UPDATE account SET credit_limit_cents = NULL WHERE id = 2")
    assert rejects(db, "UPDATE account SET credit_limit_cents = -1 WHERE id = 2"), "limit is not negative"
    assert rejects(db, "UPDATE account SET credit_limit_cents = 100 WHERE id = 1"), "only credit cards"
    db.execute("UPDATE account SET credit_limit_cents = NULL WHERE id = 1")


def test_src_limit_any_sign_any_kind():
    db = connect()
    for acct in (1, 2):
        for v in (-100000, 0, 250000, None):
            db.execute("UPDATE account SET src_limit_cents = ? WHERE id = ?", (v, acct))
    db.execute("UPDATE account SET src_limit_cents = -150000 WHERE id = 2")
    assert db.execute("SELECT src_limit_cents FROM account WHERE id = 2").fetchone() == (-150000,)


def test_notes_nullable():
    db = connect()
    assert db.execute("SELECT notes FROM account WHERE id = 1").fetchone() == (None,)
    db.execute("UPDATE account SET notes = 'CANARY account note' WHERE id = 1")
    assert db.execute("SELECT notes FROM account WHERE id = 1").fetchone() == ("CANARY account note",)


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
