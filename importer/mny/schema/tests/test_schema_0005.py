"""Schema tests for schema/0005_budgets.sql (applied on top of 0001 to 0004).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0005.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("INSERT INTO category (id, name, kind) VALUES (7, 'CANARY Food', 'expense')")
    db.execute("INSERT INTO budget (id, mode, frequency, interval_count) VALUES (1, 'advanced', 'monthly', 1)")
    db.execute("INSERT INTO budget_group (id, budget_id, kind, name, src_type) VALUES (9, 1, 'expense', 'CANARY Grp', 1)")
    return db


def rejects(db, sql):
    try:
        db.execute(sql)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 5


def test_live_budget():
    db = connect()
    assert db.execute("SELECT COUNT(*) FROM v_chk_budget_live").fetchone()[0] == 1, "no live budget is flagged"
    db.execute("UPDATE budget SET is_live = 1 WHERE id = 1")
    assert db.execute("SELECT COUNT(*) FROM v_chk_budget_live").fetchone()[0] == 0
    db.execute("INSERT INTO budget (id, mode) VALUES (3, 'essential')")
    assert rejects(db, "UPDATE budget SET is_live = 1 WHERE id = 3"), "one live budget"


def test_budget():
    db = connect()
    assert rejects(db, "INSERT INTO budget (id, mode) VALUES (2, 'simple')"), "unknown mode"
    assert rejects(db, "INSERT INTO budget (id, mode, frequency) VALUES (2, 'essential', 'fortnightly')")
    db.execute("INSERT INTO budget (id, mode) VALUES (2, 'essential')")


def test_items_and_months():
    db = connect()
    db.execute("INSERT INTO budget_item (id, budget_id, group_id, category_id, name, amount_cents, frequency,"
               " interval_count) VALUES (1, 1, 9, 7, 'CANARY Food', -30000, 'monthly', 1)")
    db.execute("INSERT INTO budget_item (id, budget_id, name, amount_cents) VALUES (2, 1, 'CANARY Income', 1072300)")
    db.execute("INSERT INTO budget_item_month VALUES (1, 12, -50000)")
    assert rejects(db, "INSERT INTO budget_item_month VALUES (1, 12, -1)"), "one amount per month"
    assert rejects(db, "INSERT INTO budget_item_month VALUES (1, 13, -1)"), "month out of range"
    assert rejects(db, "UPDATE budget_item SET is_custom = 2 WHERE id = 1"), "flag is 0 or 1"
    assert rejects(db, "INSERT INTO budget_item (id, budget_id, category_id) VALUES (3, 1, 99)"), "unknown category"
    assert rejects(db, "INSERT INTO budget_group (id, budget_id, kind, name) VALUES (10, 1, 'savings', 'x')")


def test_savings_goal():
    db = connect()
    db.execute("INSERT INTO savings_goal (id, budget_id, name) VALUES (1, 1, 'CANARY Goal')")
    assert rejects(db, "INSERT INTO savings_goal (id, budget_id, target_on) VALUES (2, 1, '4/12/2026')")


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
