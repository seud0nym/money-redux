"""Schema tests for schema/0012_category_grouping.sql (applied on top of 0001 to 0011).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0012.py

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
                              "0012_category_grouping.sql")]


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def add(db, id, parent_id=None, **extra):
    cols = {"id": id, "parent_id": parent_id, "name": f"CANARY-category-{id}", "kind": "expense", **extra}
    db.execute(f"INSERT INTO category ({', '.join(cols)}) VALUES ({', '.join('?' * len(cols))})", list(cols.values()))
    return db


def rejected(db, *args, **extra):
    try:
        add(db, *args, **extra)
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 12


def test_a_category_is_not_a_heading_unless_marked():
    assert add(connect(), 1).execute("SELECT is_grouping FROM category").fetchone() == (0,)


def test_a_top_level_row_can_be_a_heading_with_categories_under_it():
    db = add(add(connect(), 1, is_grouping=1), 2, 1)
    assert db.execute("SELECT id, is_grouping FROM category ORDER BY id").fetchall() == [(1, 1), (2, 0)]


def test_a_row_with_a_parent_is_never_a_heading():
    assert rejected(add(connect(), 1, is_grouping=1), 2, 1, is_grouping=1)


def test_other_values_are_rejected():
    assert rejected(connect(), 1, is_grouping=2)
    assert rejected(connect(), 1, is_grouping=None)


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
