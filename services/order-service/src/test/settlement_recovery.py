"""Run after packaging all six services. All failures and fixtures are confined to disposable PG16."""
import base64
import os
import subprocess
import recovery
import json
import secrets
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.request import Request

from recovery import HTTP, PROCESSES, TOKEN, SHARES, LOOKUP, start, call, sql, isolated

MATCH = secrets.token_hex(32)
SETTLE = secrets.token_hex(32)


def wait(predicate):
    for _ in range(160):
        if predicate():
            return
        time.sleep(.25)
    raise AssertionError("Settlement deadline exceeded")


def post(url, token=SETTLE, expected=200):
    try:
        response = HTTP.open(Request(url, method="POST", headers={"Authorization": "Bearer "+token}), timeout=10)
    except HTTPError as failure:
        response = failure
    with response:
        assert response.status == expected, (response.status, expected)
        if expected == 200:
            return json.loads(response.read())


def receipt_roundtrip():
    """Use real settlement receipts from this suite only. No dump touches disk."""
    tables = ("cash_captures", "inventory_transfers", "cash_payouts", "order_fills", "settlements")
    query = " union all ".join(
        f"select '{table}',to_jsonb(r)::text from {table} r" for table in tables
    ) + " order by 1,2"
    before = sql(query)
    assert len(before.splitlines()) == 2 * len(tables)
    archive = subprocess.check_output(
        ["docker", "exec", recovery.container, "pg_dump", "-Fc", "-U", "postgres", "postgres"])
    target = subprocess.check_output(
        ["docker", "run", "--rm", "-d", "--network=none", "--tmpfs", "/var/lib/postgresql/data",
         "-e", "POSTGRES_PASSWORD", "postgres:16"],
        env=dict(os.environ, POSTGRES_PASSWORD=secrets.token_hex(32)), text=True).strip()
    try:
        prefix = ["docker", "exec", "-i", target]
        wait(lambda: subprocess.run(prefix + ["pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                                    capture_output=True).returncode == 0)
        subprocess.run(prefix + ["pg_restore", "--single-transaction", "-U", "postgres", "-d", "postgres"],
                       input=archive, check=True, capture_output=True)
        actual = subprocess.check_output(prefix + ["psql", "-U", "postgres", "-Atqc", query], text=True)
        assert actual.strip() == before == sql(query)
    finally:
        subprocess.run(["docker", "stop", target], check=True, stdout=subprocess.DEVNULL)


def verify():
    user = start("user", JWT_SECRET_BASE64=base64.b64encode(secrets.token_bytes(32)).decode())
    market = start("market-data")
    account = start("account", SETTLEMENT_TOKEN=SETTLE, USER_SERVICE_BASE_URL=user, ORDER_RESERVATION_TOKEN=TOKEN,
                    PORTFOLIO_ACCOUNT_TOKEN=LOOKUP)
    portfolio = start("portfolio", USER_SERVICE_BASE_URL=user, MARKET_DATA_SERVICE_BASE_URL=market, SETTLEMENT_TOKEN=SETTLE, ACCOUNT_SERVICE_BASE_URL=account, PORTFOLIO_ACCOUNT_TOKEN=LOOKUP,
                      ORDER_SHARE_TOKEN=SHARES)
    def launch_order():
        return start("order", SETTLEMENT_TOKEN=SETTLE, MATCHING_ENABLED="true", MATCHING_TOKEN=MATCH, USER_SERVICE_BASE_URL=user,
                   ACCOUNT_SERVICE_BASE_URL=account, ORDER_RESERVATION_TOKEN=TOKEN,
                   PORTFOLIO_SERVICE_BASE_URL=portfolio, MARKET_DATA_SERVICE_BASE_URL=market,
                   ORDER_SHARE_TOKEN=SHARES)
    origin = launch_order()
    orders = origin + "/api/v1/orders"
    trades = origin + "/api/v1/trades"
    accounts = account + "/api/v1/accounts"

    def register(name):
        credentials = dict(email=name+"@example.org", password=secrets.token_hex(16))
        call(user+"/api/v1/users/register", 201, dict(firstName=name, **credentials))
        return call(user+"/api/v1/auth/login", 200, credentials)["accessToken"]

    buyer, seller, other = map(register, ("Alice", "Bob", "Carol"))
    buy_id = call(accounts, 201, {"accountType": "CASH"}, buyer)["id"]
    sell_id = call(accounts, 201, {"accountType": "CASH"}, seller)["id"]
    wallet = accounts + "/" + str(buy_id)
    call(wallet+"/deposit", 201, {"amount": 1000}, buyer, "fund")
    call(wallet+"/deposit", 200, {"amount": 1000}, buyer, "fund")
    for action in ("deposit", "withdraw"):
        call(wallet+"/"+action, (404,), {"amount": 1}, other, "foreign-"+action)
    for target in (wallet, wallet+"/transactions"):
        call(target, (404,), token=other)
    sql("insert into instruments(symbol,name,instrument_type,status) values('ABC','ABC','STOCK','ACTIVE')")
    sql(f"insert into holdings(account_id,instrument_id,quantity,average_price) values({sell_id},1,10,42)")
    holdings = portfolio+"/api/v1/portfolio/accounts/"+str(sell_id)
    for target in (holdings, holdings+"/summary", holdings+"/holdings/1"):
        call(target, (404,), token=other)
    ask = dict(accountId=sell_id, instrumentId=1, orderType="LIMIT", orderSide="SELL", quantity=4, price=90)
    bid = dict(ask, accountId=buy_id, orderSide="BUY", price=100)
    sell = call(orders, 201, ask, seller, "ask")
    buy = call(orders, 201, bid, buyer, "bid")
    for order in (buy, sell):
        target = orders+"/"+str(order["id"])
        call(target, (404,), token=other)
        call(target+"/cancel", (404,), token=other)
    call(orders, 201, dict(ask, quantity=1, price=150), seller, "other-ask")
    call(orders, 201, dict(bid, quantity=1, price=10), buyer, "other-bid")
    start("matching-engine", MATCHING_ENABLED="true", MATCHING_TOKEN=MATCH, ORDER_SERVICE_BASE_URL=origin)
    wait(lambda: sql("select count(*) from settlement_terms") == "1")
    assert sql("select count(*) from settlements") == "0"
    assert sql("select count(*) from orders where status='MATCHED_PENDING_SETTLEMENT'") == "2"
    assert sql("select count(*) from settlement_terms where reserved_cash=400 and reserved_shares=4 "
               "and total_amount=360 and settlement_status='PENDING'") == "1"
    identity, cash, shares = sql("select execution_id,buy_reference,sell_reference from settlement_terms").split("|")
    original = sql("select execution_id,price,total_amount,executed_at,buy_order_id,sell_order_id from trades")
    path = "/internal/v1/settlements/"+identity+"/"
    routes = dict(CAPTURE=account, TRANSFER=portfolio, PAYOUT=account, FILL=origin)
    for step, base in routes.items():
        call(base+path+step, (401,), {"amount":1})
        post(base+path+step, secrets.token_hex(32), 401)
        for token in (buyer, MATCH, TOKEN, SHARES, LOOKUP):
            post(base+path+step, token, 403 if (base == origin and token == MATCH or
                 base == account and token in (TOKEN, LOOKUP) or base == portfolio and token == SHARES) else 401)
        call(base+path+step, (400,), {"amount": 1}, SETTLE)
    print("Before settlement: one pending execution, 400 blocked, 4 reserved, 360 executed. Access checks passed.", flush=True)
    allowed = set()
    lost = set()
    workers = set()
    offline = set()
    racing = set()
    together = threading.Barrier(2)
    delivered = threading.Barrier(2)

    class Gate(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            assert self.headers["Authorization"] == "Bearer "+SETTLE
            assert self.path.startswith(path)
            step = self.path.split("/")[-1]
            workers.add(self.server.server_port)
            if step not in allowed:
                offline.add(step)
                self.send_error(503)
                return
            if step == "TRANSFER":
                racing.add(self.server.server_port)
                # Expire the delivery lease while the first coordinator awaits HTTP.
                if len(racing) == 1:
                    retry()
                together.wait(10)
            assert post(routes[step]+self.path) == identity
            if step == "TRANSFER":
                delivered.wait(10)
            lost.add(step)
            self.send_error(503)  # the downstream transaction committed

    def launch():
        gate = ThreadingHTTPServer(("127.0.0.1", 0), Gate)
        threading.Thread(target=gate.serve_forever, daemon=True).start()
        url = "http://127.0.0.1:"+str(gate.server_port)
        start("matching-engine", SETTLEMENT_ENABLED="true", SETTLEMENT_TOKEN=SETTLE,
              ACCOUNT_SERVICE_BASE_URL=url, PORTFOLIO_SERVICE_BASE_URL=url, ORDER_SERVICE_BASE_URL=url)
        return PROCESSES[-1]

    def retry():
        sql("update settlements set retry_at=now() where retry_at is not null")

    def kill(proc):
        proc.kill()
        proc.wait(timeout=15)

    first = launch()
    wait(lambda: "CAPTURE" in offline)
    assert sql("select count(*) from cash_captures") == "0"
    allowed.add("CAPTURE")
    retry()
    wait(lambda: "CAPTURE" in lost)
    kill(first)
    assert sql("select seller_due=360 and buyer_due=40 from settlement_clearing") == "t"
    assert sql("select count(*) from held_cash where amount=10") == "1"
    print("Killed coordinator after lost capture acknowledgement. Payables 360 + 40.", flush=True)
    workers.clear()
    retry()
    second = launch()
    wait(lambda: "TRANSFER" in offline)
    retry()
    third = launch()
    for _ in range(20):
        if len(workers) == 2:
            break
        retry()
        time.sleep(.6)
    assert len(workers) == 2
    for step in ("TRANSFER", "PAYOUT", "FILL"):
        retry()
        wait(lambda: step in offline)
        assert sql("select settlement_status from trades") == "PENDING"
        allowed.add(step)
        retry()
        wait(lambda: step in lost)
        if step == "TRANSFER":
            assert len(racing) == 2
            kill(second)
            assert sql("select seller_due+buyer_due=400 from settlement_clearing") == "t"
        else:
            assert sql("select seller_due+buyer_due=0 from settlement_clearing") == "t"
        print("Dropped committed", step, "response", flush=True)
    kill(third)
    assert sql("select count(*) from orders where status='FILLED' and filled_quantity=4") == "2"
    assert sql("select settlement_status from trades") == "PENDING"
    retry()
    final = launch()
    wait(lambda: sql("select next_step from settlement_progress") == "DONE")
    proof = sql("select settled_at from trades")
    assert proof
    kill(final)
    start("matching-engine", SETTLEMENT_ENABLED="true", SETTLEMENT_TOKEN=SETTLE,
          ACCOUNT_SERVICE_BASE_URL=account, PORTFOLIO_SERVICE_BASE_URL=portfolio,
          ORDER_SERVICE_BASE_URL=origin)
    versions = sql("select id,version from orders order by id")
    for step, base in routes.items():
        with ThreadPoolExecutor(4) as pool:
            assert list(pool.map(lambda _: post(base+path+step), range(4))) == [identity]*4
    for order, jwt in ((buy,buyer),(sell,seller)):
        url = orders+"/"+str(order["id"])
        call(url+"/cancel",409,token=jwt)
        result = call(url,200,token=jwt)
        assert result["status"] == "FILLED" and result["filledQuantity"] == 4
        assert call(trades+"/me",200,token=jwt)[0]["settlementStatus"] == "SETTLED"
    assert call(trades+"/me",200,token=other) == []
    assert call(orders,200,bid,buyer,"bid")["id"] == buy["id"]
    assert call(orders,200,ask,seller,"ask")["id"] == sell["id"]
    assert call(account+"/internal/v1/reservations/"+cash+"/RELEASE",200,
                dict(ownerId=1, accountId=buy_id, amount=400),TOKEN)["state"] == "CONSUMED"
    assert call(portfolio+"/internal/v1/share-reservations/"+shares+"/RELEASE",200,
                dict(ownerId=2,accountId=sell_id,instrumentId=1,quantity=4),SHARES)["state"] == "CONSUMED"
    assert sql("select id,version from orders order by id") == versions
    assert sql("select settled_at from trades") == proof
    assert sql("select execution_id,price,total_amount,executed_at,buy_order_id,sell_order_id from trades") == original
    assert sql("select count(*) from accounts where incoming_settlement=0 and "
               "((id=1 and available_balance=630 and blocked_balance=10) or "
               "(id=2 and available_balance=360 and blocked_balance=0))") == "2"
    assert sql("select count(*) from holdings where (account_id=1 and quantity=4 and average_price=90 "
               "and blocked_quantity=0) or (account_id=2 and quantity=6 and blocked_quantity=1 and average_price=42)") == "2"
    assert sql("select count(*) from wallet_transactions where transaction_type like 'TRADE_%'") == "3"
    assert sql("select count(*) from held_inventory where quantity=1") == "1"
    assert sql("select count(*) from held_cash where amount=10") == "1"
    print("SETTLED once, two workers, cash 630+10+360=1000, shares 4+6=10, unrelated holds intact", flush=True)

    # Exercise normal delivery with a pre-existing holding and no price improvement.
    call(orders, 201, dict(ask, quantity=2, price=75), seller, "second-ask")
    call(orders, 201, dict(bid, quantity=2, price=75), buyer, "second-bid")
    wait(lambda: sql("select count(*) from settlement_progress where next_step='DONE'") == "2")
    assert sql("select count(*) from holdings where account_id=1 and quantity=6 and average_price=85") == "1"
    assert sql("select count(*) from holdings where account_id=2 and quantity=4 and blocked_quantity=1") == "1"
    assert sql("select count(*) from wallet_transactions where transaction_type='TRADE_REFUND'") == "1"
    assert sql("select sum(available_balance+blocked_balance)=1000 from accounts") == "t"
    assert sql("select sum(buyer_due+seller_due)=0 from settlement_clearing") == "t"
    receipt_roundtrip()
    print("Normal delivery settled at 75, weighted average 85, no second refund", flush=True)


if __name__ == "__main__":
    isolated(verify)
