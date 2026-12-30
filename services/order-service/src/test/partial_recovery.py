"""Java 21 six-service partial fills. Uses the disposable PostgreSQL 16 recovery harness."""
import base64
import json
from pathlib import Path
import secrets
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import URLError
from urllib.request import Request

from recovery import HTTP, PROCESSES, TOKEN, SHARES, LOOKUP, start, call, sql, isolated
from settlement_recovery import MATCH, SETTLE, post, wait


def kill(proc):
    proc.kill()
    proc.wait(timeout=20)


def verify():
    user = start("user", JWT_SECRET_BASE64=base64.b64encode(secrets.token_bytes(32)).decode())
    market = start("market-data")
    account = start("account", SETTLEMENT_TOKEN=SETTLE, USER_SERVICE_BASE_URL=user, ORDER_RESERVATION_TOKEN=TOKEN,
                    PORTFOLIO_ACCOUNT_TOKEN=LOOKUP)
    portfolio = start("portfolio", USER_SERVICE_BASE_URL=user, MARKET_DATA_SERVICE_BASE_URL=market,
                      SETTLEMENT_TOKEN=SETTLE, ACCOUNT_SERVICE_BASE_URL=account, PORTFOLIO_ACCOUNT_TOKEN=LOOKUP,
                      ORDER_SHARE_TOKEN=SHARES)
    def launch_order():
        return start("order", MATCHING_PARTIAL_ENABLED="true", SETTLEMENT_TOKEN=SETTLE, MATCHING_ENABLED="true", MATCHING_TOKEN=MATCH, USER_SERVICE_BASE_URL=user,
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
    positions = portfolio + "/api/v1/portfolio/accounts/"
    acquired = positions + f"{buy_id}/holdings/1"
    sold = positions + f"{sell_id}/holdings/2"
    wallet = accounts + "/" + str(buy_id)
    credit = call(wallet+"/deposit", 201, {"amount": 4000}, buyer, "fund")
    assert call(wallet+"/deposit", 200, {"amount": 4000}, buyer, "fund") == credit
    order_proc = PROCESSES[-1]
    for i in (1, 2, 3):
        sql(f"insert into instruments(symbol,name,instrument_type,status) values('STK{i}','STK','STOCK','ACTIVE')")
        sql(f"insert into holdings(account_id,instrument_id,quantity,average_price) values({sell_id},{i},10,42)")

    def restart_order():
        nonlocal origin, orders, trades, order_proc
        origin = launch_order()
        orders = origin + "/api/v1/orders"
        trades = origin + "/api/v1/trades"
        order_proc = PROCESSES[-1]

    def crash_during(url, token, table):
        # Intercept the actual receiver inside its PostgreSQL transaction.
        sql("""create or replace function stall_partial() returns trigger language plpgsql as $$
               begin perform pg_sleep(6); return new; end $$""")
        sql(f"create trigger stall_partial after insert on {table} for each row execute function stall_partial()")
        with ThreadPoolExecutor(1) as pool:
            req = Request(url, method="POST",headers={"Authorization":"Bearer "+token})
            pending = pool.submit(HTTP.open, req, timeout=20)
            wait(lambda: sql("select count(*) from pg_stat_activity where wait_event='PgSleep'") == "1")
            kill(order_proc)
            try:
                pending.result()
                raise AssertionError("Expected an interrupted response")
            except (ConnectionError,URLError):
                pass
        sql(f"drop trigger stall_partial on {table}")
        restart_order()

    def place(stock, side, qty, price, key):
        buy = side == "BUY"
        body = dict(accountId=buy_id if buy else sell_id, instrumentId=stock, orderType="LIMIT",
                    orderSide=side, quantity=qty, price=price)
        return call(orders, 201, body, buyer if buy else seller, key)["id"]

    def check(oid, jwt, state, filled, pending, remaining, cancelled):
        result = call(orders+"/"+str(oid), 200, token=jwt)
        assert result["status"] == state, result
        assert (result["filledQuantity"], result["committedUnsettledQuantity"],
                result["remainingQuantity"], result["cancelledQuantity"]) == (filled, pending, remaining, cancelled), result
        return result

    def run(matching=False, settlement=False, proxy=None):
        start("matching-engine", MATCHING_ENABLED=str(matching).lower(), MATCHING_TOKEN=MATCH,
              SETTLEMENT_ENABLED=str(settlement).lower(), SETTLEMENT_TOKEN=SETTLE,
              ORDER_SERVICE_BASE_URL=proxy or origin, ACCOUNT_SERVICE_BASE_URL=proxy or account,
              PORTFOLIO_SERVICE_BASE_URL=proxy or portfolio)
        return PROCESSES[-1]

    def done(n):
        wait(lambda: sql("select count(*) from settlement_progress where next_step='DONE'") == str(n))

    def conserved():
        assert sql("""select sum(available_balance+blocked_balance)
                      +(select coalesce(sum(seller_due+buyer_due),0) from settlement_clearing)=4000 from accounts""") == "t"
        assert sql("select bool_and(total=10) from (select sum(quantity) total from holdings group by instrument_id) q") == "t"
        assert sql("select count(*) from accounts where available_balance<0 or blocked_balance<0") == "0"
        assert sql("""select bool_and(original=pending_capture+clearing+paid+improvement+residual_hold+released)
                      from cash_allocation_summary""") == "t"

    # Resting sellers establish the price-improvement example.
    first_ask = place(1,"SELL",4,90,"rest-90")
    place(1,"SELL",3,95,"rest-95")
    bid = place(1,"BUY",10,100,"large-bid")
    pair = f"/internal/v1/matching/pairs/{bid}/{first_ask}"
    crash_during(origin+pair, MATCH, "match_claims")
    assert sql("select coalesce(sum(claimed_quantity),0)=0 from orders") == "t"
    assert sql("select count(*) from match_claims") == "0"
    # Discard the committed claim reply and restart before a trade writer exists.
    with HTTP.open(Request(origin+pair,method="POST",headers={"Authorization":"Bearer "+MATCH}),timeout=15) as reply:
        assert reply.status == 200
    kill(order_proc)
    assert sql("select count(*) from match_claims") == "1"
    assert sql("select count(*) from trades") == "0"
    restart_order()
    check(bid,buyer,"MATCHING",0,4,6,0)
    sql("update match_claims set retry_at=now()")
    print("Rolled back interrupted partial claim, recovered committed allocation with lost response",flush=True)
    # Mirror the partial fill on SELL with the same beneficial owners but a separate instrument.
    ask = place(2,"SELL",10,100,"large-ask")
    place(2,"BUY",4,100,"bid-four")
    place(2,"BUY",3,100,"bid-three")
    workers = [run(matching=True), run(matching=True)]
    wait(lambda: sql("select count(*) from settlement_terms") == "4")
    check(bid,buyer,"MATCHED_PENDING_SETTLEMENT",0,7,3,0)
    check(ask,seller,"MATCHED_PENDING_SETTLEMENT",0,7,3,0)
    assert sql("select sum(reserved_cash)=700 and sum(total_amount)=645 and sum(price_improvement)=55 "
               "from settlement_terms where instrument_id=1") == "t"
    assert sql("select count(distinct execution_id) from trades") == "4"
    for proc in workers:
        kill(proc)
    call(acquired, 404, token=buyer)
    held = call(sold, 200, token=seller)
    assert held["totalQuantity"] == held["blockedQuantity"] == 10
    sell_url = orders+f"/{ask}/cancel"
    call(sell_url,404,token=other)
    crash_during(sell_url,seller,"residual_releases")
    sell_url = orders+f"/{ask}/cancel"
    assert sql("select count(*) from residual_releases") == "1"
    with ThreadPoolExecutor(2) as pool:
        replies = list(pool.map(lambda _: call(sell_url,200,token=seller),range(2)))
    assert replies[0] == replies[1]
    check(ask,seller,"CANCEL_PENDING_SETTLEMENT",0,7,0,3)
    assert sql("select blocked_quantity=7 from holdings where account_id=2 and instrument_id=2") == "t"
    conserved()
    held = call(sold, 200, token=seller)
    assert held["totalQuantity"] == 10 and held["blockedQuantity"] == 7 and held["availableQuantity"] == 3
    print("Four claims across a shared BUY and SELL. Concurrent SELL cancellation preserved seven shares.",flush=True)

    routes = dict(CAPTURE=account,TRANSFER=portfolio,PAYOUT=account,FILL=origin)
    permitted = set()
    lost = set()
    # Race scheduled recovery with operator redelivery across BOTH executions
    # on each shared order, including the first application of financial effects.
    simultaneous = {step: threading.Barrier(5) for step in routes}

    dispatch = threading.Lock()

    class Gate(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            assert self.headers["Authorization"] == "Bearer "+SETTLE
            execution, step = self.path.split("/")[-2:]
            if step in permitted:
                barrier = simultaneous[step]
                with dispatch:
                    if barrier.n_waiting == 4:
                        barrier.wait(10)
                assert post(routes[step]+self.path) == execution
                lost.add((execution,step))
            self.send_error(503)

    gate = ThreadingHTTPServer(("127.0.0.1",0),Gate)
    threading.Thread(target=gate.serve_forever,daemon=True).start()
    url = "http://127.0.0.1:"+str(gate.server_port)
    ids = sql("select execution_id from trades order by id").splitlines()
    workers = [run(settlement=True,proxy=url),run(settlement=True,proxy=url)]
    for step in routes:
        def deliver(key):
            simultaneous[step].wait(30)
            return post(routes[step]+"/internal/v1/settlements/"+key+"/"+step)

        with ThreadPoolExecutor(4) as pool:
            pending = [pool.submit(deliver,key) for key in ids]
            wait(lambda: simultaneous[step].n_waiting == 4)
            permitted.add(step)
            sql("update settlements set retry_at=now() where retry_at is not null")
            assert [task.result() for task in pending] == ids
        wait(lambda: any((key,step) in lost for key in ids))
        with ThreadPoolExecutor(4) as pool:
            assert list(pool.map(lambda key: post(routes[step]+"/internal/v1/settlements/"+key+"/"+step),ids)) == ids
        conserved()
        if step != "FILL":
            assert sql("select count(*) from domain_outbox where event_type='TRADE_SETTLED'") == "0"
        if step == "CAPTURE":
            assert sql("select blocked_balance=300 from accounts where id=1") == "t"
            assert sql("select sum(seller_due+buyer_due)=1400 from settlement_clearing") == "t"
        if step == "TRANSFER":
            assert sql("select count(*) from holdings where account_id=1 and quantity=7") == "2"
        if step == "PAYOUT":
            assert sql("select sum(seller_due+buyer_due)=0 from settlement_clearing") == "t"
        for proc in workers:
            kill(proc)
        print("Discarded replies and killed both coordinators after",step,flush=True)
        if step != "FILL":
            workers = [run(settlement=True,proxy=url),run(settlement=True,proxy=url)]
    gate.shutdown()
    gate.server_close()
    sql("update settlements set retry_at=now() where retry_at is not null")
    normal = run(matching=True,settlement=True)
    done(4)
    check(ask,seller,"PARTIALLY_FILLED_CANCELLED",7,0,0,3)
    check(bid,buyer,"PARTIALLY_FILLED",7,0,3,0)
    assert sql("select blocked_balance=300 from accounts where id=1") == "t"
    call(orders+f"/{bid}/cancel",200,token=buyer)
    terminal = check(bid,buyer,"PARTIALLY_FILLED_CANCELLED",7,0,0,3)
    assert sql("select sum(units)=300 from residual_releases where order_id="+str(bid)) == "t"
    assert sql("select available_balance=2655 and blocked_balance=0 from accounts where id=1") == "t"
    assert sql("select available_balance=1345 from accounts where id=2") == "t"
    assert sql("select quantity=7 and average_price=92.1429 from holdings where instrument_id=1 and account_id=1") == "t"
    assert sql("select count(*) from wallet_transactions where transaction_type='TRADE_REFUND'") == "2"
    assert call(trades+"/me",200,token=other) == []
    assert len(call(trades+"/me",200,token=buyer)) == 4
    call(acquired, 404, token=seller)
    purchase = call(acquired, 200, token=buyer)
    sale = call(sold, 200, token=seller)
    assert purchase["totalQuantity"] == 7 and sale["totalQuantity"] == sale["availableQuantity"] == 3
    assert purchase["quoteStatus"] == "UNAVAILABLE" and purchase["simulatedMarketValue"] is None
    conserved()
    print("1000 = 645 paid + 55 improvement + 300 released. Both cancelled tails are terminal.",flush=True)

    # When the BUY rests first, both fills use its limit and produce no improvement.
    resting = place(3,"BUY",10,100,"resting-buyer")
    place(3,"SELL",4,90,"take-four")
    done(5)
    check(resting,buyer,"PARTIALLY_FILLED",4,0,6,0)
    place(3,"SELL",3,95,"take-three")
    done(6)
    check(resting,buyer,"PARTIALLY_FILLED",7,0,3,0)
    assert sql("select sum(total_amount)=700 from trades where instrument_id=3") == "t"
    assert sql("select blocked_balance=300 from accounts where id=1") == "t"
    call(orders+f"/{resting}/cancel",200,token=buyer)
    conserved()

    def snapshot():
        return [sql("select md5(string_agg(row_to_json(t)::text,',' order by row_to_json(t)::text)) from "+table+" t")
                for table in ("wallet_transactions","accounts","holdings","trades","orders","residual_releases","domain_outbox")]
    assert sql("""select count(*)=6 and count(distinct aggregate_id)=6 from domain_outbox
                  where event_type='TRADE_SETTLED' and valid_event(event_type,payload)""") == "t"
    assert sql("""select count(*)=6 from domain_outbox where event_type='TRADE_EXECUTED'""") == "t"
    assert sql("""select count(*)=3 from domain_outbox where event_type='ORDER_CANCELLED'""") == "t"
    before = snapshot()
    kill(normal)
    kill(order_proc)
    origin = launch_order()
    orders = origin+"/api/v1/orders"
    routes["FILL"] = origin
    run(matching=True,settlement=True)
    assert call(orders+f"/{bid}/cancel",200,token=buyer) == terminal
    call(orders+f"/{ask}/cancel",200,token=seller)
    call(orders+f"/{resting}/cancel",200,token=buyer)
    for key in sql("select execution_id from trades").splitlines():
        for step, base in routes.items():
            assert post(base+"/internal/v1/settlements/"+key+"/"+step) == key
    assert call(acquired, 200, token=buyer) == purchase
    assert call(sold, 200, token=seller) == sale
    # Replay the original funding request after balances changed and workers restarted.
    assert call(wallet+"/deposit", 200, {"amount": 4000}, buyer, "fund") == credit
    assert sql("select count(*) from wallet_transactions where transaction_type='DEPOSIT'") == "1"
    assert before == snapshot()
    print("Six settled trades and all economic snapshots unchanged after restart and replay.",flush=True)
    one = place(1,"BUY",3,100,"cancel-after-one")
    place(1,"SELL",1,90,"one-share")
    done(7)
    check(one,buyer,"PARTIALLY_FILLED",1,0,2,0)
    call(orders+f"/{one}/cancel",200,token=buyer)
    check(one,buyer,"PARTIALLY_FILLED_CANCELLED",1,0,0,2)
    assert sql("select units=200 from residual_releases where order_id="+str(one)) == "t"
    conserved()
    integrity = Path(__file__).resolve().parents[4] / "scripts/deploy/integrity.sql"
    valid, backlog = sql(integrity.read_text()).splitlines()
    assert valid == "t"
    # The relay is disabled here. Unpublished events are expected.
    counts = json.loads(backlog)
    assert all(counts[k] == 0 for k in ("placements", "cancellations", "claims", "pending"))
    assert counts["events"] > 0
    assert sql("select count(*) from trades where settlement_status='SETTLED'") == "7"
    print("Single settled fill retained, two unclaimed units cancelled.",flush=True)


if __name__ == "__main__":
    isolated(verify)
