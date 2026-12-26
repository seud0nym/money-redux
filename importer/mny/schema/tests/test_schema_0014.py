"""Schema tests for schema/0014_auto_enter_days.sql (applied on top of 0001 to 0013).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0014.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql", "0008_source_identity.sql",
                              "0009_bill_links.sql", "0010_holding_values.sql", "0011_card_payment.sql",
                              "0012_category_grouping.sql", "0013_schedule_line_transfer.sql",
                              "0014_auto_enter_days.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def schedule(db, auto_enter, days):
    db.execute("INSERT INTO schedule (id, amount_cents, frequency, start_on, next_due_on, auto_enter, auto_enter_days)"
               " VALUES (1, -100, 'monthly', '2026-01-31', '2026-02-28', ?, ?)", (auto_enter, days))
    return db


def rejected(auto_enter, days):
    try:
        schedule(connect(), auto_enter, days)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 14


def test_the_days_are_zero_unless_given():
    db = connect()
    db.execute("INSERT INTO schedule (id, amount_cents, frequency, start_on, next_due_on)"
               " VALUES (1, -100, 'monthly', '2026-01-31', '2026-02-28')")
    assert db.execute("SELECT auto_enter_days FROM schedule").fetchone() == (0,)


def test_an_automatic_bill_has_zero_or_more_days():
    for days in (0, 1, 3):
        db = schedule(connect(), 1, days)
        assert db.execute("SELECT auto_enter_days FROM schedule").fetchone() == (days,)


def test_negative_or_missing_days_are_rejected():
    assert rejected(1, -1)
    assert rejected(1, None)
    assert rejected(1, "CANARY-days")


def test_only_an_automatic_bill_has_days():
    assert rejected(0, 3)
    assert not rejected(0, 0)


if __name__ == "__main__":
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_") and callable(v)]
    failed = 0
    for t in tests:
        try:
            t()
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, type(e).__name__)
    print(f"{len(tests) - failed}/{len(tests)}")
    sys.exit(1 if failed else 0)
