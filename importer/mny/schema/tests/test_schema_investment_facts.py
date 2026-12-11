"""Tests for importer/mny/scripts/investment-facts.sql, the counts-only script of issue 67, run on the full staging
schema so that a schema change that breaks the script fails here.
Run from the repo root:  python3 -I importer/mny/schema/tests/test_schema_investment_facts.py

All data here is synthetic.
"""
import sqlite3
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SCHEMAS = sorted(HERE.glob("[0-9][0-9][0-9][0-9]_*.sql"))
SCRIPT = HERE.parent / "scripts" / "investment-facts.sql"


def connect():
    db = sqlite3.connect(":memory:")
    for s in SCHEMAS:
        db.executescript(s.read_text(encoding="utf-8"))
    db.execute("PRAGMA foreign_keys = ON")
    return db


def seed(db):
    db.execute("PRAGMA foreign_keys = OFF")  # the transfer pair links forward; checked below with foreign_key_check
    db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (1,'CANARY_INV_ONE','investment','2000-01-01')")
    db.execute("INSERT INTO account (id,name,kind,opened_on) VALUES (2,'CANARY_INV_TWO','investment','2000-01-01')")
    db.execute("INSERT INTO security (id,name,kind) VALUES (5,'CANARY_SEC','other')")
    # id, account, security, act, amount, transfer partner, quantity, commission, lot type
    for r in [
        (10, 1, 5, 1, 1000, None, 1000000, 500, -1),   # buy
        (11, 1, -1, 3, -200, None, None, None, None),   # dividend, Money's "no security"
        (12, 1, None, 2, -900, None, 1000000, 0, 1),    # sell with no security: V2 would refuse it
        (13, 1, 5, 33, 0, 14, 2000000, None, 1),        # transfer out, paired with 14
        (14, 2, 5, 32, 0, 13, 2000000, None, -1),       # transfer in, paired with 13
        (15, 1, 5, 32, 0, None, 1000000, None, -1),     # transfer in, unlinked
        (16, 1, 5, 33, 0, 15, 1000000, None, -1),       # links to 15, which does not link back
    ]:
        db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents,"
                   "transfer_investment_id,quantity_e6,commission_cents,src_lot_type)"
                   " VALUES (?,?,'2020-01-01',?,?,?,?,?,?,?)", r)
    db.commit()
    assert db.execute("PRAGMA foreign_key_check").fetchall() == [], "seed keeps the foreign keys"
    db.execute("PRAGMA foreign_keys = ON")


def run_script(db):
    """The script's result sets, keyed by their chk label: a list of rows as dicts, each without the label."""
    sql = "\n".join(line for line in SCRIPT.read_text(encoding="utf-8").splitlines() if not line.startswith("."))
    out = {}
    for stmt in sql.split(";"):
        if not any(line.strip() and not line.strip().startswith("--") for line in stmt.splitlines()):
            continue
        cur = db.execute(stmt)
        names = [d[0] for d in cur.description]
        for row in cur.fetchall():
            d = dict(zip(names, row))
            out.setdefault(d.pop("chk"), []).append(d)
    return out


def by_act(result, label):
    return {r.pop("src_act"): r for r in result[label]}


def test_amount_signs(db):
    signs = by_act(run_script(db), "1 amount sign")
    assert signs[1] == {"n_rows": 1, "n_neg": 0, "n_zero": 0, "n_pos": 1, "n_void": 0}, signs[1]
    assert signs[3]["n_neg"] == 1 and signs[32]["n_zero"] == 2, signs


def test_security(db):
    sec = by_act(run_script(db), "2 security")
    assert sec[2]["n_null"] == 1 and sec[2]["v2_rule"] == "required", sec[2]
    assert sec[3]["n_negative"] == 1 and sec[3]["n_null"] == 0 and sec[3]["v2_rule"] == "allowed", sec[3]
    assert sec[1]["n_negative"] == 0 and sec[1]["n_dangling"] == 0, "no NULL counts where every value is null"


def test_dangling_security(db):
    db.execute("PRAGMA foreign_keys = OFF")
    db.execute("INSERT INTO investment_txn (id,account_id,posted_on,src_security_id,src_act,amount_cents)"
               " VALUES (20,1,'2020-01-01',99,13,0)")
    sec = by_act(run_script(db), "2 security")
    db.rollback()
    db.execute("PRAGMA foreign_keys = ON")
    assert sec[13]["n_dangling"] == 1, sec[13]


def test_transfers(db):
    res = run_script(db)
    xfer = by_act(res, "3a transfer")
    assert xfer[32]["n_rows"] == 2 and xfer[32]["n_unlinked"] == 1, xfer[32]
    assert xfer[33]["n_unlinked"] == 0 and xfer[33]["n_partner_missing"] == 0, xfer[33]
    pairs = res["3b pairs"][0]
    assert pairs["n_linked"] == 3 and pairs["n_not_paired"] == 1, pairs
    assert pairs["n_same_account"] == 0 and pairs["n_wrong_activity"] == 0, pairs


def test_lot_types_and_negatives(db):
    res = run_script(db)
    lots = {(r["src_lot_type"], r["src_act"]): r["n_rows"] for r in res["4 lot type"]}
    assert lots[(-1, 32)] == 2 and lots[(1, 33)] == 1 and lots[(None, 3)] == 1, lots
    assert res.get("4b lot src_type") is None, "no lots seeded"
    neg = res["5 negatives"][0]
    assert neg == {"n_neg_quantity": 0, "n_neg_price": 0, "n_neg_commission": 0, "n_null_act": 0,
                   "n_unknown_act": 0}, neg


TESTS = [test_amount_signs, test_security, test_dangling_security, test_transfers, test_lot_types_and_negatives]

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
