"""Opt-in five-service recovery test. Run after packaging all five services with Java 21."""
import base64
import json
import os
import re
import secrets
import signal
import subprocess as sp
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, build_opener, ProxyHandler

SERVICES = Path(__file__).resolve().parents[3]
HTTP = build_opener(ProxyHandler({}))
TOKEN = secrets.token_hex(32)
SHARES = secrets.token_hex(32)
LOOKUP = secrets.token_hex(32)
PASSWORD = secrets.token_hex(24)
PROCESSES = []


def sql(statement):
    return sp.check_output(["docker", "exec", "-i", container, "psql", "-U", "postgres",
                            "-v", "ON_ERROR_STOP=1", "-Atq"], input=statement, text=True).strip()


def start(name, *, listen="0", **config):
    jar, = (SERVICES / (name + "-service") / "target").glob("*.jar")
    env = {k: os.environ[k] for k in ("PATH", "HOME", "JAVA_HOME") if k in os.environ}
    env.update(DB_URL="jdbc:postgresql://" + port + "/postgres", DB_USERNAME="postgres",
               DB_PASSWORD=PASSWORD, **config)
    with tempfile.TemporaryFile() as log:
        proc = sp.Popen(["java", "-Xmx300m", "-jar", str(jar), "--server.address=127.0.0.1",
                         "--server.port=" + listen, "--management.health.redis.enabled=false"],
                        env=env, stdout=log, stderr=sp.STDOUT)
        PROCESSES.append(proc)
        for _ in range(180):
            data = os.pread(log.fileno(), 2000000, 0)
            if proc.poll() is not None:
                raise RuntimeError(name + " failed to start")
            if re.search(rb"Started \w+ServiceApplication in", data):
                print("Started", name, flush=True)
                return "http://127.0.0.1:" + re.search(rb"Tomcat started on port (\d+)", data)[1].decode()
            time.sleep(0.5)
    raise TimeoutError(name)


def call(url, expected, body=None, token=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    try:
        response = HTTP.open(Request(url, json.dumps(body).encode() if body else None, headers,
                                     method="POST" if url.endswith("/cancel") else None), timeout=20)
    except HTTPError as error:
        response = error
    if isinstance(expected, tuple):
        assert response.status in expected, (url, expected, response.status)
        return response.status
    assert response.status == expected, (url, expected, response.status)
    if expected == 401:
        assert token.encode() not in response.read()
        return None
    return json.loads(response.read(), parse_float=Decimal)


committed = threading.Event()
resume = threading.Event()


class FaultProxy(BaseHTTPRequestHandler):
    mode = "normal"
    cancellation = "normal"

    def log_message(self, *args):
        pass

    def do_POST(self):
        shares = self.path.startswith("/internal/v1/share-reservations/")
        assert shares or self.path.startswith("/internal/v1/reservations/")
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            body = b""
            while size := int(self.rfile.readline().strip(), 16):
                body += self.rfile.read(size)
                assert self.rfile.read(2) == b"\r\n"
            self.rfile.readline()
        else:
            body = self.rfile.read(int(self.headers["Content-Length"]))
        mode = self.mode if self.path.endswith("/RESERVE") else "normal"
        strict = self.headers.get("X-Accepted-Order") == "true"
        if strict:
            assert self.path.endswith("/RELEASE")
            mode = self.cancellation
        if shares and self.path.endswith("/CANCEL"):
            assert self.headers["Authorization"] == "Bearer " + SHARES
            mode = self.cancellation
        if mode == "crash-before":
            committed.set()
            resume.wait(20)
            return
        if mode == "offline":
            self.send_error(503)
            return
        if mode == "before":
            time.sleep(5)  # Exceed the service default three-second read timeout.
            return
        request = Request((portfolio if shares else accounts) + self.path, body, {"Content-Type": "application/json",
                                                      "Authorization": self.headers["Authorization"]})
        if strict:
            request.add_header("X-Accepted-Order", "true")
        with HTTP.open(request, timeout=10) as response:
            data = response.read()
        if mode == "crash":
            committed.set()
            resume.wait(20)
            return
        if mode == "after":
            time.sleep(5)  # Exceed the service default three-second read timeout.
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def orders_url():
    return start("order", ORDER_RESERVATION_TOKEN=TOKEN, USER_SERVICE_BASE_URL=users,
                 ORDER_SHARE_TOKEN=SHARES, PORTFOLIO_SERVICE_BASE_URL="http://127.0.0.1:" + str(proxy.server_port),
                 MARKET_DATA_SERVICE_BASE_URL=market,
                 PLACEMENT_RECOVERY_DELAY_MS="500", PLACEMENT_RETRY_SECONDS="60",
                 ACCOUNT_SERVICE_BASE_URL="http://127.0.0.1:" + str(proxy.server_port)) + "/api/v1/orders"


def reconcile(key, state, abandon=False):
    # Only fixed test keys, on the disposable container. Advance the recovery clock.
    expiry = ",created_at=now()-interval '1 hour'" if abandon else ""
    sql(f"update order_placements set retry_at=now(){expiry} where request_key='{key}'")
    for _ in range(60):
        if sql(f"select state from order_placements where request_key='{key}'") == state:
            return
        time.sleep(0.2)
    raise AssertionError((key, state))


def verify():
    global accounts, users, market, proxy, portfolio, TOKEN
    signing = base64.b64encode(secrets.token_bytes(32)).decode()
    users = start("user", JWT_SECRET_BASE64=signing, SPRING_APPLICATION_JSON=json.dumps({"jwt":{"ttl-seconds":45}}))
    user_process = PROCESSES[-1]
    market = start("market-data")
    accounts = start("account", USER_SERVICE_BASE_URL=users, ORDER_RESERVATION_TOKEN=TOKEN,
                     PORTFOLIO_ACCOUNT_TOKEN=LOOKUP)
    account_process = PROCESSES[-1]
    portfolio = start("portfolio", ACCOUNT_SERVICE_BASE_URL=accounts, PORTFOLIO_ACCOUNT_TOKEN=LOOKUP,
                      ORDER_SHARE_TOKEN=SHARES)
    proxy = ThreadingHTTPServer(("127.0.0.1", 0), FaultProxy)
    threading.Thread(target=proxy.serve_forever, daemon=True).start()
    orders = orders_url()
    identity = {"email": "test@example.org", "password": secrets.token_hex(15)}
    call(users + "/api/v1/users/register", 201, dict(firstName="Test", **identity))
    jwt = call(users + "/api/v1/auth/login", 200, identity)["accessToken"]
    account = accounts + "/api/v1/accounts"
    account_id = call(account, 201, {"accountType": "CASH"}, jwt)["id"]
    account += "/" + str(account_id)
    call(account + "/deposit", 201, {"amount": 10000}, jwt, "fund")
    sql("insert into instruments(symbol,name,instrument_type,status) values ('TEST','Test','STOCK','ACTIVE')")
    body = dict(accountId=account_id, instrumentId=1, orderSide="BUY", orderType="LIMIT", quantity=5, price=400)

    def check(available, blocked, blocks, releases, accepted):
        wallet = call(account, 200, token=jwt)
        assert (wallet["availableBalance"], wallet["blockedBalance"]) == (available, blocked)
        assert sql("select count(*) from wallet_transactions where transaction_type='ORDER_BLOCK'") == str(blocks)
        assert sql("select count(*) from wallet_transactions where transaction_type='ORDER_RELEASE'") == str(releases)
        assert sql("select count(*) from orders") == str(accepted)
        assert sql("""select count(*) from order_placements p join wallet_reservations r using(reference)
                      where p.state='ACCEPTED' and r.state='HELD' and p.quantity*p.price=r.amount""") == str(accepted)

    FaultProxy.mode = "before"
    call(orders, 503, body, jwt, "before")
    reconcile("before", "RELEASED")
    check(10000, 0, 0, 0, 0)
    print("Timeout before delivery fenced", flush=True)

    FaultProxy.mode = "after"
    call(orders, 503, body, jwt, "after")
    check(8000, 2000, 1, 0, 0)
    original = call(orders, 200, body, jwt, "after")
    assert original["status"] == "PENDING" and original["filledQuantity"] == 0
    check(8000, 2000, 1, 0, 1)
    print("Lost response replayed once", flush=True)

    FaultProxy.mode = "crash"
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(call, orders, 503, body, jwt, "crash")
        assert committed.wait(10)
        PROCESSES[-1].kill()
        PROCESSES[-1].wait()
        resume.set()
        try:
            pending.result()
        except ConnectionError:
            pass
    check(6000, 4000, 2, 0, 1)
    # Simulate a drained, single-key cutover while the committed hold awaits acknowledgement.
    reference = sql("select reference from order_placements where request_key='crash'")
    previous, TOKEN = TOKEN, secrets.token_hex(32)
    for process in (account_process, user_process):
        process.terminate()
        process.wait(timeout=30)
    assert start("user", listen=users.rsplit(":",1)[1], JWT_SECRET_BASE64=signing) == users
    assert start("account", listen=accounts.rsplit(":",1)[1], USER_SERVICE_BASE_URL=users,
                 ORDER_RESERVATION_TOKEN=TOKEN, PORTFOLIO_ACCOUNT_TOKEN=LOOKUP) == accounts
    call(accounts + "/internal/v1/reservations/" + reference + "/CHECK", 401,
         dict(ownerId=1, accountId=account_id, amount=2000), previous)
    expiry = json.loads(base64.urlsafe_b64decode(jwt.split(".")[1] + "==="))["exp"]
    assert expiry <= time.time() + 46
    time.sleep(max(0, expiry - time.time() + 1))
    call(users + "/api/v1/users/me", 401, token=jwt)
    orders = orders_url()
    reconcile("crash", "ACCEPTED")
    assert sql("select reference from order_placements where request_key='crash'") == reference
    jwt = call(users + "/api/v1/auth/login", 200, identity)["accessToken"]
    assert call(orders, 200, body, jwt, "after") == original
    second = call(orders, 200, body, jwt, "crash")
    check(6000, 4000, 2, 0, 2)
    print("Restart reconciled committed hold", flush=True)

    FaultProxy.mode = "after"
    call(orders, 503, body, jwt, "abandon")
    check(4000, 6000, 3, 0, 2)
    reconcile("abandon", "RELEASED", True)
    reconcile("crash", "ACCEPTED", True)
    call(orders, 409, body, jwt, "abandon")
    check(6000, 4000, 3, 1, 2)
    print("Abandoned hold released once, accepted holds intact", flush=True)

    reference = sql("select reference from order_placements where request_key='after'")
    call(accounts + "/internal/v1/reservations/" + reference + "/RELEASE", 401,
         dict(ownerId=1, accountId=account_id, amount=2000), jwt)
    FaultProxy.mode = "normal"
    barrier = threading.Barrier(2)

    def compete(key):
        barrier.wait(10)
        return call(orders, (201, 409), dict(body, quantity=10), jwt, key)

    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(compete, ["first", "second"])) == [201, 409]
    check(2000, 8000, 4, 1, 3)
    assert call(orders + "/me?status=PENDING", 200, token=jwt)["totalElements"] == 3
    print("User release denied, concurrent 4000 orders against 6000 returned 201 and 409", flush=True)


    def cancel_url(order):
        return orders + "/" + str(order["id"]) + "/cancel"

    def verify_refund(order, available, blocked, releases):
        cancelled = dict(order, status="CANCELLED", remainingQuantity=0, cancelledQuantity=order["quantity"])
        assert call(cancel_url(order), 200, token=jwt) == cancelled
        wallet = call(account, 200, token=jwt)
        assert (wallet["availableBalance"], wallet["blockedBalance"]) == (available, blocked)
        assert available + blocked == 10000
        assert sql("select count(*) from wallet_transactions where transaction_type='ORDER_BLOCK'") == "4"
        assert sql("select count(*) from wallet_transactions where transaction_type='ORDER_RELEASE'") == str(releases)
        assert sql(f"""select count(*) from order_placements p join wallet_reservations r using(reference)
                       join wallet_transactions w on w.reference_id=p.reference::text
                       where p.order_id={order['id']} and p.state='ACCEPTED' and r.state='RELEASED'
                       and w.transaction_type='ORDER_RELEASE' and w.amount=r.amount""") == "1"

    for mode in ("offline", "before", "after"):
        FaultProxy.cancellation = mode
        call(cancel_url(original), 503, token=jwt)
        assert call(orders + "/" + str(original["id"]), 200, token=jwt)["status"] == "CANCELLING"
        if mode != "after":
            check(2000, 8000, 4, 1, 3)
    FaultProxy.cancellation = "normal"
    verify_refund(original, 4000, 6000, 2)
    assert call(orders, 200, body, jwt, "after") == dict(original, status="CANCELLED", remainingQuantity=0, cancelledQuantity=original["quantity"])
    print("Cancellation survived outage, pre-delivery timeout and lost refund response", flush=True)

    committed.clear()
    resume.clear()
    FaultProxy.cancellation = "crash"
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(call, cancel_url(second), 503, None, jwt)
        assert committed.wait(10)
        PROCESSES[-1].kill()
        PROCESSES[-1].wait()
        resume.set()
        try:
            pending.result()
        except ConnectionError:
            pass
    assert sql(f"select status from orders where id={second['id']}") == "CANCELLING"
    assert sql("select count(*) from wallet_transactions where transaction_type='ORDER_RELEASE'") == "3"
    FaultProxy.cancellation = "normal"
    sql("update orders set cancel_retry_at=now() where status='CANCELLING'")
    orders = orders_url()
    for _ in range(60):
        if sql("select count(*) from orders where status='CANCELLED'") == "2":
            break
        time.sleep(0.2)
    else:
        raise AssertionError("Restart failed to finalize refund")
    verify_refund(second, 6000, 4000, 3)
    remaining = call(orders + "/me?status=PENDING", 200, token=jwt)["content"][0]
    barrier = threading.Barrier(2)

    def cancel_concurrently(_):
        barrier.wait(10)
        return call(cancel_url(remaining), 200, token=jwt)

    with ThreadPoolExecutor(2) as pool:
        assert list(pool.map(cancel_concurrently, range(2))) == [dict(remaining, status="CANCELLED", remainingQuantity=0, cancelledQuantity=remaining["quantity"])] * 2
    verify_refund(remaining, 10000, 0, 4)
    assert call(orders + "/me?status=CANCELLED", 200, token=jwt)["totalElements"] == 3
    # Simulated inventory exists only in the disposable database.
    sell = dict(body, orderSide="SELL", quantity=2)
    sql("update instruments set instrument_type='ETF'")
    call(orders, 409, sell, jwt, "not-stock")
    sql("update instruments set instrument_type='STOCK',status='INACTIVE'")
    call(orders, 409, sell, jwt, "not-active")
    sql("update instruments set status='ACTIVE'")
    call(orders, 404, sell, jwt, "no-inventory")
    sql(f"insert into holdings(account_id,instrument_id,quantity,average_price) values({account_id},1,10,42)")
    call(orders, 404, sell, jwt, "no-inventory")
    sql("update accounts set status='BLOCKED'")
    call(orders, 409, sell, jwt, "inactive")
    sql("update accounts set status='ACTIVE'")
    other = dict(identity, email="other@example.org")
    call(users + "/api/v1/users/register", 201, dict(firstName="Other", **other))
    foreign = call(users + "/api/v1/auth/login", 200, other)["accessToken"]
    call(orders, 404, sell, foreign, "foreign")
    call(portfolio + "/internal/v1/share-reservations/" + reference + "/RESERVE", 401,
         dict(ownerId=1, accountId=account_id, instrumentId=1, quantity=1), jwt)
    cash = call(account, 200, token=jwt)
    entries = sql("select count(*) from wallet_transactions")

    def inventory(blocked, accepted):
        assert sql(f"""select count(*) from holdings where quantity=10 and average_price=42
                       and blocked_quantity={blocked} and account_id={account_id}""") == "1"
        assert sql(f"select coalesce(sum(quantity),0)={blocked} from share_reservations where state='HELD'") == "t"
        assert sql("""select count(*) from orders o join order_placements p on o.id=p.order_id
                      join share_reservations r using(reference) where p.state='ACCEPTED' and p.order_side='SELL'
                      and o.order_side='SELL' and o.status='PENDING' and o.filled_quantity=0 and o.reserved_amount is null
                      and r.state='HELD' and r.quantity=o.quantity and r.account_id=o.account_id
                      and r.instrument_id=o.instrument_id and r.owner_id=o.owner_id""") == str(accepted)
        assert call(account, 200, token=jwt) == cash
        assert sql("select count(*) from wallet_transactions") == entries

    # Terminate Order after its placement commit but before delivery to Portfolio.
    committed.clear()
    resume.clear()
    FaultProxy.mode = "crash-before"
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(call, orders, 503, sell, jwt, "sell-unsent")
        assert committed.wait(10)
        PROCESSES[-1].kill()
        PROCESSES[-1].wait()
        resume.set()
        try:
            pending.result()
        except ConnectionError:
            pass
    assert sql("select state from order_placements where request_key='sell-unsent'") == "RESERVING"
    orders = orders_url()
    reconcile("sell-unsent", "RELEASED")
    call(orders, 409, sell, jwt, "sell-unsent")
    inventory(0, 0)
    print("Restart fenced unsent SELL without blocking shares", flush=True)
    for mode in ("offline", "before"):
        FaultProxy.mode = mode
        call(orders, 503, sell, jwt, "sell-" + mode)
        reconcile("sell-" + mode, "RELEASED")
        inventory(0, 0)
    FaultProxy.mode = "after"
    call(orders, 503, sell, jwt, "sell-after")
    inventory(2, 0)
    placed = call(orders, 200, sell, jwt, "sell-after")
    assert placed["orderSide"] == "SELL" and "reservedAmount" not in placed
    call(cancel_url(placed), 404, token=foreign)
    call(orders + "/" + str(placed["id"]), 404, token=foreign)
    call(orders, 409, body, jwt, "sell-after")
    inventory(2, 1)
    call(orders, 503, sell, jwt, "sell-abandon")
    inventory(4, 1)
    reconcile("sell-abandon", "RELEASED", True)
    reconcile("sell-after", "ACCEPTED", True)
    inventory(2, 1)
    print("SELL ownership, denial, outage, lost response and compensation passed", flush=True)

    committed.clear()
    resume.clear()
    FaultProxy.mode = "crash"
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(call, orders, 503, sell, jwt, "sell-crash")
        assert committed.wait(10)
        PROCESSES[-1].kill()
        PROCESSES[-1].wait()
        resume.set()
        try:
            pending.result()
        except ConnectionError:
            pass
    inventory(4, 1)
    FaultProxy.mode = "normal"
    orders = orders_url()
    reconcile("sell-crash", "ACCEPTED")
    recovered_sell = call(orders, 200, sell, jwt, "sell-crash")
    assert call(orders, 200, sell, jwt, "sell-after") == placed
    inventory(4, 2)
    barrier = threading.Barrier(2)

    def compete_sell(key):
        barrier.wait(10)
        return call(orders, (201, 409), dict(sell, quantity=4), jwt, key)

    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(compete_sell, ["sell-a", "sell-b"])) == [201, 409]
    inventory(8, 3)
    print("SELL restart and concurrent requests passed, total 10 blocked 8 available 2, cash unchanged", flush=True)
    remaining_sell, = [o for o in call(orders + "/me?status=PENDING", 200, token=jwt)["content"]
                       if o["quantity"] == 4]
    original_ref = sql("select reference from order_placements where request_key='sell-after'")
    internal = portfolio + "/internal/v1/share-reservations/" + original_ref + "/CANCEL"
    command = dict(orderId=placed["id"], command=dict(ownerId=1, accountId=account_id, instrumentId=1, quantity=2))
    for denied in (jwt, TOKEN, LOOKUP):
        call(internal, 401, command, denied)

    def released(count):
        assert sql("""select count(*) from share_reservations r join order_placements p using(reference)
                      join orders o on o.id=p.order_id where p.state='ACCEPTED' and o.order_side='SELL'
                      and r.cancelled_order_id=o.id and r.state='RELEASED' and o.quantity=r.quantity""") == str(count)
        assert sql("select count(*) from trades") == "0"

    for mode in ("offline", "before", "after"):
        FaultProxy.cancellation = mode
        failure = call(cancel_url(placed), 503, token=jwt)
        assert original_ref not in str(failure)
        assert call(orders + "/" + str(placed["id"]), 200, token=jwt)["status"] == "CANCELLING"
        inventory(6 if mode == "after" else 8, 2)
        released(1 if mode == "after" else 0)
    FaultProxy.cancellation = "normal"
    assert call(cancel_url(placed), 200, token=jwt) == dict(placed, status="CANCELLED", remainingQuantity=0, cancelledQuantity=placed["quantity"])
    assert call(orders, 200, sell, jwt, "sell-after") == dict(placed, status="CANCELLED", remainingQuantity=0, cancelledQuantity=placed["quantity"])
    assert sql("select reference from order_placements where request_key='sell-after'") == original_ref
    print("SELL cancel outage, pre-delivery timeout and lost receipt recovered once", flush=True)

    def crash_cancel(order, mode, proofs):
        committed.clear()
        resume.clear()
        FaultProxy.cancellation = mode
        with ThreadPoolExecutor(1) as pool:
            pending = pool.submit(call, cancel_url(order), 503, None, jwt)
            assert committed.wait(10)
            PROCESSES[-1].kill()
            PROCESSES[-1].wait()
            resume.set()
            try:
                pending.result()
            except ConnectionError:
                pass
        oid = order["id"]
        assert sql(f"select status from orders where id={oid}") == "CANCELLING"
        released(proofs)
        FaultProxy.cancellation = "normal"
        sql(f"update orders set cancel_retry_at=now() where id={oid}")
        restarted = orders_url()
        for _ in range(60):
            if sql(f"select status from orders where id={oid}") == "CANCELLED":
                return restarted
            time.sleep(0.2)
        raise AssertionError("SELL cancellation failed to recover")

    orders = crash_cancel(recovered_sell, "crash-before", 1)
    released(2)
    inventory(4, 1)
    orders = crash_cancel(remaining_sell, "crash", 3)
    released(3)
    inventory(0, 0)
    assert call(cancel_url(remaining_sell), 200, token=jwt) == dict(remaining_sell, status="CANCELLED", remainingQuantity=0, cancelledQuantity=remaining_sell["quantity"])
    print("SELL restart before and after release passed, three durable proofs, 10 available", flush=True)

    replacement = call(orders, 201, dict(sell, quantity=10), jwt, "reuse-all")
    inventory(10, 1)
    assert call(cancel_url(placed), 200, token=jwt) == dict(placed, status="CANCELLED", remainingQuantity=0, cancelledQuantity=placed["quantity"])
    inventory(10, 1)
    barrier = threading.Barrier(2)

    def cancel_sell(_):
        barrier.wait(10)
        return call(cancel_url(replacement), 200, token=jwt)

    with ThreadPoolExecutor(2) as pool:
        assert list(pool.map(cancel_sell, range(2))) == [dict(replacement, status="CANCELLED", remainingQuantity=0, cancelledQuantity=replacement["quantity"])] * 2
    inventory(0, 0)
    released(4)
    history = call(orders + "/me?status=CANCELLED", 200, token=jwt)
    assert history["totalElements"] == 7
    assert sorted(o["orderSide"] for o in history["content"]) == ["BUY"] * 3 + ["SELL"] * 4
    print("Concurrent SELL cancel and inventory reuse passed, 10 owned, 0 blocked, cash and ledger unchanged", flush=True)
    sql("update users set status='BLOCKED'")
    call(cancel_url(replacement), 401, token=jwt)
    call(cancel_url(second), 401, token=jwt)
    call(orders, 401, sell, jwt, "blocked")
    print("Restart completed refund, concurrent cancel restored 10000/0, blocked JWT denied", flush=True)


def isolated(verify):
    global container, port
    if not __debug__:
        raise RuntimeError("Assertions required")
    # Let cancellation unwind through the same cleanup as a failed assertion.
    previous = signal.signal(signal.SIGTERM, signal.default_int_handler)
    container = sp.check_output(["docker", "run", "--rm", "-d", "-e", "POSTGRES_PASSWORD",
                                 "-p", "127.0.0.1::5432", "--tmpfs", "/var/lib/postgresql/data", "postgres:16"],
                                env=dict(os.environ, POSTGRES_PASSWORD=PASSWORD), text=True).strip()
    try:
        port = sp.check_output(["docker", "port", container, "5432/tcp"], text=True).strip()
        verify()
    finally:
        signal.signal(signal.SIGTERM, previous)
        try:
            for process in reversed(PROCESSES):
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=30)
                    except sp.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=10)
        finally:
            sp.run(["docker", "stop", container], check=True, stdout=sp.DEVNULL)


if __name__ == "__main__":
    isolated(verify)
