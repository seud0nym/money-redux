"""Schema tests for schema/0003_investments.sql (applied on top of 0001 and 0002).
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_0003.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = [HERE / "0001_staging.sql", HERE / "0002_classifications_loyalty.sql", HERE / "0003_investments.sql"]


def connect():
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys = ON")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def rejects(db, sql):
    try:
        db.execute(sql)
    except sqlite3.IntegrityError:
        return True
    return False


def rows(db, sql):
    return db.execute(sql).fetchall()


def seed(db):
    db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (1,'Cash One','bank','2000-01-01')")
    db.execute("INSERT INTO account (id,name,kind,opened_on,opening_balance_cents) VALUES (2,'Invest Two','investment','2000-01-01',0)")
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents) VALUES (10,1,'2025-01-01',-50000)")
    db.execute("INSERT INTO txn_split (txn_id,split_no,amount_cents) VALUES (10,0,-50000)")
    db.commit()


def test_version(db):
    assert rows(db, "PRAGMA user_version") == [(3,)]


def test_investment_rows_do_not_count_as_cash(db):
    db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents,transfer_txn_id)"
               " VALUES (20,2,'2025-01-01',7,1,-50000,10)")
    db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_act,amount_cents) VALUES (21,2,'2025-02-01',3,1200)")
    assert rows(db, "SELECT balance_cents FROM v_account_balance WHERE account_id = 2") == [(0,)]
    assert rows(db, "SELECT balance_cents FROM v_account_balance WHERE account_id = 1") == [(-50000,)]
    for view in ("v_chk_transfers", "v_chk_split_totals", "v_chk_split_transfers"):
        assert rows(db, f"SELECT * FROM {view}") == [], view
    db.rollback()


def test_constraints(db):
    assert rejects(db, "INSERT INTO investment_txn (id,account_id,posted_on,amount_cents) VALUES (30,9,'2025-01-01',1)"), \
        "account must exist"
    assert rejects(db, "INSERT INTO investment_txn (id,account_id,posted_on,amount_cents) VALUES (31,2,'2025-02-30',1)"), \
        "date validated"
    assert rejects(db, "INSERT INTO investment_txn (id,account_id,posted_on,amount_cents) VALUES (32,2,'2025-01-01',1.5)"), \
        "integer cents"
    assert rejects(db, "INSERT INTO investment_txn (id,account_id,posted_on,amount_cents,transfer_investment_id)"
                       " VALUES (33,2,'2025-01-01',1,33)"), "not linked to itself"
    assert rejects(db, "INSERT INTO investment_txn (id,account_id,posted_on,amount_cents,transfer_txn_id)"
                       " VALUES (34,2,'2025-01-01',1,999)"), "cash side must exist"
    db.rollback()


def test_value_view_and_lots(db):
    db.execute("INSERT INTO security (id,name,src_type,is_hidden) VALUES (7,'Sec Seven',1,0),(8,'Sec Eight',1,1)")
    db.execute("INSERT INTO holding (account_id,security_id,quantity_e6) VALUES (2,7,10000000)")      # 10 units
    db.execute("INSERT INTO security_price (security_id,as_of,price_micros) VALUES (7,'2025-01-01',1500000),"
               "(7,'2025-06-01',2250000)")                                                         # latest 2.25
    assert rows(db, "SELECT cash_cents, holdings_cents, value_cents FROM v_account_value WHERE account_id = 2") == \
        [(0, 2250, 2250)]
    # Link investment account 2 to cash account 1 (balance -500.00): Money shows it inside 2's value.
    db.execute("UPDATE account SET related_account_id = 1 WHERE id = 2")
    assert rows(db, "SELECT related_cash_cents, value_cents FROM v_account_value WHERE account_id = 2") == \
        [(-50000, 2250 - 50000)]
    assert rows(db, "SELECT value_cents FROM v_account_value WHERE account_id = 1") == [(-50000,)], \
        "the cash account keeps its own value"
    db.execute("UPDATE account SET related_account_id = NULL WHERE id = 2")
    db.execute("UPDATE account SET related_account_id = 2 WHERE id = 1")
    assert rows(db, "SELECT related_cash_cents FROM v_account_value WHERE account_id = 2") == [(-50000,)], \
        "link in either direction"
    db.execute("UPDATE account SET related_account_id = NULL WHERE id = 1")
    db.execute("INSERT INTO holding (account_id,security_id,quantity_e6) VALUES (2,8,1000000)")       # no price
    assert rows(db, "SELECT value_cents, unpriced FROM v_account_value WHERE account_id = 2") == [(None, 1)]
    db.execute("INSERT INTO investment_lot (id,account_id,security_id,quantity_e6,opened_on) VALUES (1,2,7,10000000,'2024-01-01')")
    assert rejects(db, "INSERT INTO investment_lot (id,account_id,security_id,quantity_e6) VALUES (2,2,99,1)"), \
        "security must exist"
    assert rejects(db, "INSERT INTO security (id,name,is_hidden) VALUES (9,'X',2)"), "is_hidden is 0 or 1"
    db.rollback()


TESTS = [test_version, test_investment_rows_do_not_count_as_cash, test_constraints, test_value_view_and_lots]

if __name__ == "__main__":
    db = connect()
    seed(db)
    failed = 0
    for t in TESTS:
        try:
            t(db)
            print("PASS", t.__name__)
        except AssertionError as e:
            failed += 1
            print("FAIL", t.__name__, "->", e)
        except sqlite3.Error as e:
            failed += 1
            print("ERROR", t.__name__, "->", type(e).__name__, e)
    print(f"\n{len(TESTS) - failed}/{len(TESTS)} passed")
    sys.exit(1 if failed else 0)
