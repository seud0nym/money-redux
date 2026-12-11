"""Schema tests for schema/0010_holding_values.sql (applied on top of 0001 to 0009).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0010.py

All data here is synthetic. The edge case is the one from issue 237: 179.811243 units at 95.920893 is exactly
1724765.4999999999 cents, which rounds to 1724765 (a floating-point product gives 1724766).
"""
import re
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / n for n in ("0001_staging.sql", "0002_classifications_loyalty.sql", "0003_investments.sql",
                              "0004_loans.sql", "0005_budgets.sql", "0006_institutions.sql",
                              "0007_payees_classifications.sql", "0008_source_identity.sql",
                              "0009_bill_links.sql", "0010_holding_values.sql")]

EDGE_QTY = 179_811_243
EDGE_PRICE = 95_920_893
EDGE_VALUE = 1_724_765


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("INSERT INTO account (id, name, kind, opened_on, opening_balance_cents) "
               "VALUES (1, 'CANARY-invest', 'investment', '2026-01-01', 10000)")
    db.execute("INSERT INTO security (id, name) VALUES (1, 'CANARY-security')")
    db.execute("INSERT INTO security (id, name) VALUES (2, 'CANARY-security-two')")
    return db


def add_price(db, sid, as_of, micros):
    db.execute("INSERT INTO security_price (security_id, as_of, price_micros) VALUES (?, ?, ?)", (sid, as_of, micros))


def add_holding(db, account=1, security=1, qty=EDGE_QTY, **extra):
    cols = {"account_id": account, "security_id": security, "quantity_e6": qty, **extra}
    db.execute(f"INSERT INTO holding ({', '.join(cols)}) VALUES ({', '.join('?' * len(cols))})", list(cols.values()))


def rejected(fn):
    try:
        fn()
    except sqlite3.IntegrityError:
        return True
    return False


def test_version():
    assert connect().execute("PRAGMA user_version").fetchone()[0] == 10


def test_holding_value_columns_default_to_null():
    db = connect()
    add_holding(db)
    assert db.execute("SELECT price_as_of, value_cents FROM holding").fetchone() == (None, None)


def test_value_without_a_price_date_is_rejected():
    db = connect()
    assert rejected(lambda: add_holding(db, value_cents=100))


def test_negative_value_is_rejected():
    db = connect()
    assert rejected(lambda: add_holding(db, price_as_of="2026-03-01", value_cents=-1))


def test_bad_price_date_is_rejected():
    for bad in ("2026-02-30", "2026-1-5", "not-a-date"):
        db = connect()
        assert rejected(lambda: add_holding(db, price_as_of=bad)), bad


def test_zero_value_with_a_price_date_is_accepted():
    db = connect()
    add_holding(db, price_as_of="2026-03-01", value_cents=0)
    assert db.execute("SELECT value_cents FROM holding").fetchone() == (0,)


def test_price_date_without_a_value_is_accepted_for_a_value_too_large():
    db = connect()
    add_holding(db, price_as_of="2026-03-01", value_cents=None)
    assert db.execute("SELECT price_as_of, value_cents FROM holding").fetchone() == ("2026-03-01", None)


def test_holding_value_view_returns_the_stored_value_exactly():
    db = connect()
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_holding(db, price_as_of="2026-03-01", value_cents=EDGE_VALUE)
    row = db.execute("SELECT account_id, security_id, quantity_e6, price_as_of, price_micros, value_cents, "
                     "typeof(value_cents) FROM v_holding_value").fetchone()
    assert row == (1, 1, EDGE_QTY, "2026-03-01", EDGE_PRICE, EDGE_VALUE, "integer"), row


def test_holding_value_view_has_the_same_columns_as_before():
    db = connect()
    cols = [r[1] for r in db.execute("PRAGMA table_info(v_holding_value)")]
    assert cols == ["account_id", "security_id", "quantity_e6", "price_as_of", "price_micros", "value_cents"], cols


def test_holding_value_view_takes_the_price_at_the_stored_date_not_a_later_or_earlier_one():
    db = connect()
    add_price(db, 1, "2026-02-01", 1_000_000)
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_price(db, 1, "2026-04-01", 7_000_000)
    add_holding(db, price_as_of="2026-03-01", value_cents=EDGE_VALUE)
    assert db.execute("SELECT price_as_of, price_micros, value_cents FROM v_holding_value").fetchone() == (
        "2026-03-01", EDGE_PRICE, EDGE_VALUE)


def test_holding_value_view_does_not_recompute_the_value():
    # A stored value that is not quantity x price is returned as stored: the view does no arithmetic.
    db = connect()
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_holding(db, price_as_of="2026-03-01", value_cents=42)
    assert db.execute("SELECT value_cents FROM v_holding_value").fetchone() == (42,)


def test_unpriced_holding_shows_null_price_and_value():
    db = connect()
    add_holding(db)
    assert db.execute("SELECT price_as_of, price_micros, value_cents FROM v_holding_value").fetchone() == (
        None, None, None)


def test_account_value_is_cash_plus_stored_holdings():
    db = connect()
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_price(db, 2, "2026-03-01", 2_000_000)
    add_holding(db, security=1, price_as_of="2026-03-01", value_cents=EDGE_VALUE)
    add_holding(db, security=2, qty=3_000_000, price_as_of="2026-03-01", value_cents=600)
    assert db.execute("SELECT cash_cents, holdings_cents, unpriced, value_cents FROM v_account_value "
                      "WHERE account_id = 1").fetchone() == (10000, EDGE_VALUE + 600, 0, 10000 + EDGE_VALUE + 600)


def test_account_value_is_null_when_a_stored_value_is_null():
    db = connect()
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_holding(db, security=1, price_as_of="2026-03-01", value_cents=EDGE_VALUE)
    add_holding(db, security=2, qty=3_000_000)
    row = db.execute("SELECT holdings_cents, unpriced, value_cents FROM v_account_value WHERE account_id = 1").fetchone()
    assert row == (EDGE_VALUE, 1, None), row


def test_check_view_is_empty_when_dates_are_in_step():
    db = connect()
    add_price(db, 1, "2026-02-01", 1_000_000)
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_holding(db, security=1, price_as_of="2026-03-01", value_cents=EDGE_VALUE)
    add_holding(db, security=2, qty=3_000_000)  # no price, NULL date
    assert db.execute("SELECT * FROM v_chk_holding_value").fetchall() == []


def test_check_view_columns():
    db = connect()
    assert [r[1] for r in db.execute("PRAGMA table_info(v_chk_holding_value)")] == ["account_id", "security_id"]


def test_check_view_fires_for_a_stale_date():
    db = connect()
    add_price(db, 1, "2026-02-01", 1_000_000)
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_holding(db, price_as_of="2026-02-01", value_cents=EDGE_QTY // 100)
    assert db.execute("SELECT account_id, security_id FROM v_chk_holding_value").fetchall() == [(1, 1)]


def test_check_view_fires_for_a_null_date_while_a_price_exists():
    db = connect()
    add_price(db, 1, "2026-03-01", EDGE_PRICE)
    add_holding(db)
    assert db.execute("SELECT account_id, security_id FROM v_chk_holding_value").fetchall() == [(1, 1)]


def test_check_view_fires_for_a_date_while_the_security_has_no_price():
    db = connect()
    add_holding(db, price_as_of="2026-03-01", value_cents=100)
    assert db.execute("SELECT account_id, security_id FROM v_chk_holding_value").fetchall() == [(1, 1)]


def test_no_view_multiplies_scaled_values():
    db = connect()
    views = db.execute("SELECT name, sql FROM sqlite_master WHERE type = 'view'").fetchall()
    assert views
    for name, sql in views:
        stripped = re.sub(r"--[^\n]*", "", sql)
        stripped = re.sub(r"COUNT\(\s*\*\s*\)", "", stripped, flags=re.IGNORECASE)
        assert "*" not in stripped, f"view {name} contains '*'"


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
