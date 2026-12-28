"""Run with Java 21 after packaging all six services. Uses a disposable PostgreSQL 16."""
import base64
import json
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request
from urllib.error import HTTPError, URLError
from concurrent.futures import ThreadPoolExecutor

from recovery import HTTP, PROCESSES, TOKEN, SHARES, LOOKUP, start, call, sql, isolated

MATCH = secrets.token_hex(32)
claimed = threading.Event()
recorded = threading.Event()
resume = threading.Event()
race = threading.Event()
discoveries = threading.Barrier(2)
confirmations = threading.Barrier(2)
identities = []
unavailable = threading.Event()
stale = threading.Event()
cancelled = threading.Event()
rejected = threading.Event()
drop_ack = threading.Event()
race_done = threading.Event()


class Gate(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def forward(self):
        assert self.headers["Authorization"] == "Bearer " + MATCH
        if self.path.endswith("/confirm") and not recorded.is_set():
            recorded.set()
            resume.wait(30)
            return
        req = Request(origin + self.path, method=self.command,
                      headers={"Authorization": "Bearer " + MATCH})
        if stale.is_set() and "/pairs/" in self.path:
            assert cancelled.wait(10)
        try:
            response = HTTP.open(req, timeout=10)
        except HTTPError as failure:
            if stale.is_set() and failure.code == 409:
                rejected.set()
            self.send_error(failure.code)
            return
        except (URLError, ConnectionError):
            unavailable.set()
            self.send_error(503)
            return
        with response:
            if self.path.endswith("/next") and cancelled.is_set() and response.status == 200:
                raise AssertionError("Cancelled order was rediscovered")
            data = response.read()
            if race.is_set() and self.path.endswith("/next") and data:
                discoveries.wait(2)
            if race.is_set() and "/pairs/" in self.path:
                identities.append(json.loads(data)["executionId"])
            if race.is_set() and self.path.endswith("/confirm"):
                confirmations.wait(2)
                race.clear()
            if "/pairs/" in self.path and not claimed.is_set():
                claimed.set()
                resume.wait(30)
                return
            if self.path.endswith("/confirm") and not drop_ack.is_set():
                drop_ack.set()
                self.send_error(503)  # discard committed acknowledgement
                return
            if self.path.endswith("/next") and data and race_done.is_set():
                stale.set()
            self.send_response(response.status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    do_GET = do_POST = forward


def verify():
    global origin
    user = start("user", JWT_SECRET_BASE64=base64.b64encode(secrets.token_bytes(32)).decode())
    market = start("market-data")
    account = start("account", USER_SERVICE_BASE_URL=user, ORDER_RESERVATION_TOKEN=TOKEN,
                    PORTFOLIO_ACCOUNT_TOKEN=LOOKUP)
    portfolio = start("portfolio", ACCOUNT_SERVICE_BASE_URL=account, PORTFOLIO_ACCOUNT_TOKEN=LOOKUP,
                      ORDER_SHARE_TOKEN=SHARES)
    def launch_order():
        return start("order", MATCHING_ENABLED="true", MATCHING_TOKEN=MATCH, USER_SERVICE_BASE_URL=user,
                   ACCOUNT_SERVICE_BASE_URL=account, ORDER_RESERVATION_TOKEN=TOKEN,
                   PORTFOLIO_SERVICE_BASE_URL=portfolio, MARKET_DATA_SERVICE_BASE_URL=market,
                   ORDER_SHARE_TOKEN=SHARES)
    origin = launch_order()
    order_process = PROCESSES[-1]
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
    sql("insert into instruments(symbol,name,instrument_type,status) values('ABC','ABC','STOCK','ACTIVE')")
    sql(f"insert into holdings(account_id,instrument_id,quantity,average_price) values({sell_id},1,10,42)")
    ask = dict(accountId=sell_id, instrumentId=1, orderType="LIMIT", orderSide="SELL", quantity=4, price=90)
    bid = dict(ask, accountId=buy_id, orderSide="BUY", price=100)
    sell = call(orders, 201, ask, seller, "ask")
    buy = call(orders, 201, bid, buyer, "bid")
    for credential in (buyer, TOKEN, SHARES, LOOKUP):
        call(origin+"/internal/v1/matching/next", 401, token=credential)
    proxy = ThreadingHTTPServer(("127.0.0.1", 0), Gate)
    threading.Thread(target=proxy.serve_forever, daemon=True).start()

    def launch():
        start("matching-engine", MATCHING_ENABLED="true", MATCHING_TOKEN=MATCH, MATCHING_DELAY_MS="200",
              ORDER_SERVICE_BASE_URL="http://127.0.0.1:"+str(proxy.server_port))

    references = sql("select string_agg(reference::text,',' order by order_side) from order_placements")
    assert sql("select count(*) from orders where status='PENDING'") == "2"
    assert sql("select count(*) from trades") == "0"
    pair = origin + "/internal/v1/matching/pairs/" + str(buy["id"]) + "/" + str(sell["id"])
    call(pair, 401, {"ignored": True}, buyer)
    # Stall inside the disposable database after the claim insert but before commit.
    sql("""create function stall_claim() returns trigger language plpgsql as $$
           begin perform pg_sleep(5); return new; end $$;
           create trigger stall before update on orders for each row
           when (new.status='MATCHING') execute function stall_claim();""")
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(call, pair, 200, {"ignored": True}, MATCH)
        for _ in range(50):
            if sql("select count(*) from pg_stat_activity where wait_event='PgSleep'") == "1":
                break
            time.sleep(.05)
        else:
            raise AssertionError("Did not intercept claim")
        order_process.kill()
        order_process.wait()
        try:
            pending.result()
            raise AssertionError("Claim unexpectedly committed")
        except (ConnectionError, URLError):
            pass
    launch()
    assert unavailable.wait(15)
    PROCESSES[-1].kill()
    PROCESSES[-1].wait()
    sql("drop trigger stall on orders; drop function stall_claim()")
    assert sql("select count(*) from match_claims") == "0"
    assert sql("select count(*) from orders where status='PENDING'") == "2"
    assert sql("select count(*) from held_cash cross join held_inventory") == "1"
    origin = launch_order()
    orders, trades = origin + "/api/v1/orders", origin + "/api/v1/trades"
    print("Order process crash before commit, outage and rollback verified", flush=True)
    execution = None
    for event, expected in ((claimed, "0"), (recorded, "1")):
        resume.clear()
        launch()
        assert event.wait(20)
        PROCESSES[-1].kill()
        PROCESSES[-1].wait()
        resume.set()
        assert sql("select count(*) from orders where status='MATCHING'") == "2"
        assert sql("select count(*) from trades") == expected
        assert sql("select count(*) from match_claims") == "1"
        execution = execution or sql("select execution_id from match_claims")
        assert sql("select execution_id from match_claims") == execution
        assert sql("select buy_reference::text||','||sell_reference::text from match_claims") == references
        call(orders+"/"+str(sell["id"])+"/cancel", 409, token=seller)
        call(orders+"/"+str(buy["id"])+"/cancel", 409, token=buyer)
        assert call(trades+"/me", 200, token=buyer) == []
        sql("update match_claims set retry_at=now()")
        print("Killed worker with durable trade count", expected, flush=True)
    launch()
    for _ in range(50):
        if sql("select count(*) from match_claims where confirmed_at is not null") == "1":
            break
        time.sleep(.2)
    assert sql("select count(*) from trades") == "1"
    assert sql("select count(*) from trades join match_claims using(execution_id) where confirmed_at is not null") == "1"
    for token, order, body, key in ((buyer, buy, bid, "bid"), (seller, sell, ask, "ask")):
        assert call(orders, 200, body, token, key) == dict(order, status="MATCHED_PENDING_SETTLEMENT", remainingQuantity=0, committedUnsettledQuantity=order["quantity"])
        receipt, = call(trades+"/me", 200, token=token)
        assert receipt["orderId"] == order["id"] and receipt["side"] == body["orderSide"]
        assert receipt["totalAmount"] == 360 and receipt["price"] == 90
        assert "executionId" not in receipt and "ownerId" not in receipt
        call(orders+"/"+str(order["id"])+"/cancel", 409, token=token)
    call(trades+"/"+str(receipt["id"]), 404, token=other)
    balance = call(wallet, 200, token=buyer)
    assert (balance["availableBalance"], balance["blockedBalance"]) == (600,400)
    assert sql("select count(*) from wallet_transactions") == "2"
    assert sql("select count(*) from holdings where quantity=10 and blocked_quantity=4 and average_price=42") == "1"
    assert sql("select count(*) from wallet_reservations where state='HELD'") == "1"
    assert sql("select count(*) from share_reservations where state='HELD'") == "1"
    assert drop_ack.wait(5)
    assert sql("select execution_id from trades") == execution
    assert sql("select count(*) from holdings") == "1"
    assert sql(f"select count(*) from accounts where id={sell_id} and available_balance=0 and blocked_balance=0") == "1"
    assert sql("""select count(*) from settlement_terms where buyer_id=1 and seller_id=2 and reserved_cash=400
                  and reserved_shares=4 and quantity=4 and price=90 and total_amount=360
                  and price_improvement=40 and settlement_status='PENDING'""") == "1"
    assert receipt["settlementStatus"] == "PENDING"
    assert call(trades+"/me", 200, token=other) == []
    # Exercise delayed compensation with real service identities after confirmation.
    cash, shares = references.split(",")
    call(account+"/internal/v1/reservations/"+cash+"/RELEASE", (500,),
         dict(ownerId=1, accountId=buy_id, amount=400), TOKEN)
    call(portfolio+"/internal/v1/share-reservations/"+shares+"/RELEASE", (503,),
         dict(ownerId=2, accountId=sell_id, instrumentId=1, quantity=4), SHARES)
    assert call(wallet, 200, token=buyer) == balance
    assert sql("select count(*) from wallet_transactions") == "2"
    assert sql("select count(*) from holdings where quantity=10 and blocked_quantity=4") == "1"
    assert sql("select count(*) from held_cash") == sql("select count(*) from held_inventory") == "1"
    print("Delayed cash and inventory compensation rolled back", flush=True)
    print("Confirmed one trade at 90, total 360, 400 cash and 4 shares still reserved", flush=True)

    # Two live worker JVMs discover the same next pair before either submits its claim.
    launch()
    race.set()
    call(orders, 201, ask, seller, "second-ask")
    call(orders, 201, bid, buyer, "second-bid")
    for _ in range(100):
        if not race.is_set():
            break
        time.sleep(.1)
    assert not race.is_set() and len(identities) == 2 and len(set(identities)) == 1
    assert identities[0] != execution
    assert sql("select count(*) from trades") == "2"
    assert sql("select count(*) from match_claims where confirmed_at is not null") == "2"
    assert sql("select count(*) from orders where status='MATCHED_PENDING_SETTLEMENT' and filled_quantity=0") == "4"
    assert sql("select count(*) from held_cash") == sql("select count(*) from held_inventory") == "2"
    print("Two live workers replayed one UUID for the second pair with exactly one additional trade", flush=True)
    # Stop one contender and hold the other between discovery and the claim HTTP request.
    PROCESSES[-1].kill()
    PROCESSES[-1].wait()
    race_done.set()
    last = call(orders, 201, dict(ask, quantity=1), seller, "race-ask")
    call(orders, 201, dict(bid, quantity=1), buyer, "race-bid")
    assert stale.wait(10)
    assert call(orders+"/"+str(last["id"])+"/cancel", 200, token=seller)["status"] == "CANCELLED"
    cancelled.set()
    assert rejected.wait(10)
    assert sql("select count(*) from trades") == sql("select count(*) from match_claims") == "2"
    assert sql("select count(*) from holdings where blocked_quantity=8") == "1"
    print("SELL cancellation beat stale live worker discovery, claim rejected with 409", flush=True)
    race_done.clear()
    stale.clear()
    cancelled.clear()
    # Leave the earlier unmatched quantity-one BUY untouched. Seed a 100-order
    # compatible workload through normal authenticated placement and reservation APIs.
    for i in range(50):
        call(orders, 201, dict(ask, quantity=0.01), seller, "batch-s-"+str(i))
    for i in range(50):
        call(orders, 201, dict(bid, quantity=0.01), buyer, "batch-b-"+str(i))
    for _ in range(150):
        if sql("select count(*) from match_claims where confirmed_at is not null") == "52":
            break
        time.sleep(.2)
    assert sql("select count(*) from settlement_terms where quantity=0.01 and total_amount=0.90") == "50"
    assert sql("select count(*) from orders where status='PENDING' and quantity=1") == "1"
    assert sql("select count(*) from trades") == "52"
    assert sql("select deadlocks from pg_stat_database where datname=current_database()") == "0"
    print("100 additional orders produced 50 exact executions without deadlocks", flush=True)
    proxy.shutdown()


if __name__ == "__main__":
    isolated(verify)
