"""Schema tests for schema/0001_staging.sql.  Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema.py

All data here is synthetic. Keep it that way: never paste real payees, memos or amounts into tests.
"""
import sqlite3
import sys
from pathlib import Path

SCHEMA = Path(__file__).resolve().parent.parent / "0001_staging.sql"


def connect():
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys = ON")
    db.executescript(SCHEMA.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def rejects(db, sql, params=()):
    """True if the statement is rejected by the database."""
    try:
        db.execute(sql, params)
    except sqlite3.IntegrityError:
        return True
    return False


def rows(db, sql, params=()):
    return db.execute(sql, params).fetchall()


def seed(db):
    db.execute("INSERT INTO account (id,name,kind,opened_on,opening_balance_cents) VALUES (1,'Acct One','bank','2000-01-01',100000)")
    db.execute("INSERT INTO account (id,name,kind,opened_on,opening_balance_cents) VALUES (2,'Acct Two','bank','2000-01-01',0)")
    db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (3,'Acct Invest','investment','2010-01-01')")
    db.execute("INSERT INTO category (id,name,kind) VALUES (1,'Cat A','expense')")
    db.execute("INSERT INTO category (id,name,kind) VALUES (2,'Cat Income','income')")
    db.execute("INSERT INTO category (id,parent_id,name,kind) VALUES (3,1,'Cat A Sub','expense')")
    db.execute("INSERT INTO payee (id,name) VALUES (1,'Payee One')")
    db.commit()  # so a later rollback() in one test cannot discard the seed data


def test_money_must_be_integer(db):
    assert rejects(db, "INSERT INTO txn (account_id,posted_on,amount_cents) VALUES (1,'2025-01-01',12.5)"), \
        "fractional cents must be rejected"
    assert not rejects(db, "INSERT INTO txn (account_id,posted_on,amount_cents) VALUES (1,'2025-01-01',12.0)")
    db.rollback()


def test_dates_validated(db):
    assert rejects(db, "INSERT INTO txn (account_id,posted_on,amount_cents) VALUES (1,'2025-02-30',100)")
    assert rejects(db, "INSERT INTO txn (account_id,posted_on,amount_cents) VALUES (1,'01/02/2025',100)")
    assert rejects(db, "INSERT INTO txn (account_id,posted_on,amount_cents) VALUES (1,'2025-1-2',100)")


def test_register_balance_and_splits(db):
    # opening 1000.00; -123.45 split across two categories, +50.00 income, void -999.00
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents,payee_id) VALUES (10,1,'2025-07-01',-12345,1)")
    db.execute("INSERT INTO txn_split (txn_id,split_no,category_id,amount_cents) VALUES (10,0,3,-10000),(10,1,1,-2345)")
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents) VALUES (11,1,'2025-07-02',5000)")
    db.execute("INSERT INTO txn_split (txn_id,split_no,category_id,amount_cents) VALUES (11,0,2,5000)")
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents,is_void) VALUES (12,1,'2025-07-03',-99900,1)")
    bal = rows(db, "SELECT id, balance_cents FROM v_txn_register WHERE account_id=1 ORDER BY posted_on,id")
    assert bal == [(10, 100000 - 12345), (11, 100000 - 12345 + 5000), (12, 100000 - 12345 + 5000)], bal
    assert rows(db, "SELECT balance_cents FROM v_account_balance WHERE account_id=1") == [(100000 - 12345 + 5000,)]
    assert rows(db, "SELECT balance_cents FROM v_account_balance WHERE account_id=2") == [(0,)]
    assert rows(db, "SELECT * FROM v_chk_split_totals WHERE txn_id IN (10,11,12)") == []
    # break a split total -> must be flagged
    db.execute("UPDATE txn_split SET amount_cents = -9000 WHERE txn_id=10 AND split_no=0")
    assert [r[0] for r in rows(db, "SELECT txn_id FROM v_chk_split_totals")] == [10]
    db.execute("UPDATE txn_split SET amount_cents = -10000 WHERE txn_id=10 AND split_no=0")
    assert rejects(db, "INSERT INTO txn_split (txn_id,split_no,amount_cents) VALUES (10,0,1)"), "duplicate split number"


def test_transfers_two_rows(db):
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents) VALUES (20,1,'2025-07-05',-20000)")
    db.execute("INSERT INTO txn (id,account_id,posted_on,amount_cents,transfer_txn_id) VALUES (21,2,'2025-07-05',20000,20)")
    db.execute("UPDATE txn SET transfer_txn_id = 21 WHERE id = 20")
    assert rows(db, "SELECT * FROM v_chk_transfers") == []
    # one-sided link flagged
    db.execute("UPDATE txn SET transfer_txn_id = NULL WHERE id = 20")
    assert {r[0] for r in rows(db, "SELECT txn_id FROM v_chk_transfers")} == {21}
    db.execute("UPDATE txn SET transfer_txn_id = 21 WHERE id = 20")
    # amounts not summing to zero flagged
    db.execute("UPDATE txn SET amount_cents = 19999 WHERE id = 21")
    assert {r[0] for r in rows(db, "SELECT txn_id FROM v_chk_transfers")} == {20, 21}
    db.execute("UPDATE txn SET amount_cents = 20000 WHERE id = 21")
    assert rows(db, "SELECT * FROM v_chk_transfers") == []
    # transfers carry no splits, so they are excluded from the split-total check
    assert rows(db, "SELECT * FROM v_chk_split_totals WHERE txn_id IN (20,21)") == []
    assert rejects(db, "UPDATE txn SET transfer_txn_id = id WHERE id = 20"), "cannot transfer to itself"


def test_cleared_state(db):
    assert rejects(db, "UPDATE txn SET cleared_state='bogus' WHERE id=10")
    assert not rejects(db, "UPDATE txn SET cleared_state='reconciled' WHERE id=10")
    assert not rejects(db, "UPDATE txn SET cleared_state='uncleared' WHERE id=10")


def test_holdings_and_value(db):
    db.execute("INSERT INTO security (id,name,symbol,kind) VALUES (1,'Security One','SEC1','share')")
    db.execute("INSERT INTO security (id,name,kind) VALUES (2,'Security Two','managed_fund')")
    db.execute("INSERT INTO security_price (security_id,as_of,price_micros) VALUES (1,'2025-06-30',45123400),(1,'2025-07-31',46000000)")
    db.execute("INSERT INTO holding (account_id,security_id,quantity_e6) VALUES (3,1,40000000),(3,2,1500000)")
    got = {r[1]: r[4:] for r in rows(db, "SELECT * FROM v_holding_value")}
    # 40 units x $46.00 (the later price wins) = $1,840.00
    assert rows(db, "SELECT price_as_of, value_cents FROM v_holding_value WHERE security_id=1") == [('2025-07-31', 184000)]
    # a security with no price has an unknown value, not zero
    assert rows(db, "SELECT value_cents FROM v_holding_value WHERE security_id=2") == [(None,)]
    # rounding to the nearest cent: 0.333333 units x $1.00 = $0.333333 -> 33 cents
    db.execute("INSERT INTO security_price (security_id,as_of,price_micros) VALUES (2,'2025-07-31',1000000)")
    db.execute("UPDATE holding SET quantity_e6 = 333333 WHERE security_id = 2")
    assert rows(db, "SELECT value_cents FROM v_holding_value WHERE security_id=2") == [(33,)]
    # very large position must not overflow 64-bit integer arithmetic: 5,000,000 units x $400
    db.execute("UPDATE holding SET quantity_e6 = 5000000000000 WHERE security_id = 1")
    db.execute("UPDATE security_price SET price_micros = 400000000 WHERE security_id=1 AND as_of='2025-07-31'")
    assert rows(db, "SELECT value_cents FROM v_holding_value WHERE security_id=1") == [(200000000000,)]
    assert rejects(db, "INSERT INTO holding (account_id,security_id,quantity_e6) VALUES (1,1,0)"), "zero holdings are not emitted"
    assert rejects(db, "INSERT INTO security_price (security_id,as_of,price_micros) VALUES (1,'2025-08-01',-1)")


def test_schedules(db):
    db.execute("INSERT INTO schedule (id,account_id,payee_id,amount_cents,frequency,interval_count,month_day,start_on,next_due_on) "
               "VALUES (1,1,1,-6000,'monthly',3,-1,'2025-01-31','2025-10-31')")
    db.execute("INSERT INTO schedule_split (schedule_id,split_no,category_id,amount_cents) VALUES (1,0,1,-6000)")
    assert rows(db, "SELECT * FROM v_chk_schedule_totals") == []
    db.execute("UPDATE schedule_split SET amount_cents = -5000 WHERE schedule_id=1")
    assert rows(db, "SELECT schedule_id FROM v_chk_schedule_totals") == [(1,)]
    db.execute("UPDATE schedule_split SET amount_cents = -6000 WHERE schedule_id=1")
    assert rejects(db, "INSERT INTO schedule (account_id,amount_cents,frequency,start_on,next_due_on,transfer_account_id) "
                       "VALUES (1,-1,'monthly','2025-01-01','2025-01-01',1)"), "transfer to same account"
    assert rejects(db, "INSERT INTO schedule (account_id,amount_cents,frequency,start_on,next_due_on) "
                       "VALUES (1,-1,'fortnightly','2025-01-01','2025-01-01')"), "fortnightly is weekly x2"
    assert rejects(db, "INSERT INTO schedule (account_id,amount_cents,frequency,month_day,start_on,next_due_on) "
                       "VALUES (1,-1,'monthly',0,'2025-01-01','2025-01-01')")


def test_names_and_foreign_keys(db):
    assert rejects(db, "INSERT INTO account (name,kind,opened_on) VALUES ('acct one','bank','2000-01-01')"), "account names are unique, case-insensitively"
    assert not rejects(db, "INSERT INTO payee (name) VALUES ('Payee One')"), "duplicate payee names are allowed; the loader maps by id"
    assert rejects(db, "INSERT INTO category (name,kind) VALUES ('Cat A','expense')"), "duplicate top-level category name"
    assert not rejects(db, "INSERT INTO category (parent_id,name,kind) VALUES (1,'Another Sub','expense')")
    assert rejects(db, "INSERT INTO txn (account_id,posted_on,amount_cents) VALUES (999,'2025-01-01',1)"), "FK enforced"
    assert rejects(db, "DELETE FROM account WHERE id = 1"), "cannot delete an account that has transactions"
    assert rejects(db, "INSERT INTO account (name,kind,opened_on,closed_on) VALUES ('X','bank','2020-01-01','2019-01-01')"), "closed before opened"
    db.rollback()


def test_no_triggers_and_meta(db):
    assert rows(db, "SELECT name FROM sqlite_master WHERE type='trigger'") == [], "this schema has no triggers"
    db.execute("INSERT INTO meta (key,value) VALUES ('schema_version','1')")
    assert rejects(db, "INSERT INTO meta (key,value) VALUES ('schema_version','2')")
    db.rollback()


def test_integrity_views_clean(db):
    for view in ("v_chk_transfers", "v_chk_split_totals", "v_chk_schedule_totals"):
        got = rows(db, f"SELECT * FROM {view}")
        assert got == [], f"{view}: {got}"


TESTS = [
    test_money_must_be_integer, test_dates_validated, test_register_balance_and_splits, test_transfers_two_rows,
    test_cleared_state, test_holdings_and_value, test_schedules, test_names_and_foreign_keys,
    test_no_triggers_and_meta, test_integrity_views_clean,
]

if __name__ == "__main__":
    db = connect()
    assert rows(db, "PRAGMA user_version") == [(1,)]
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
