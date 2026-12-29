import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import { Search, ArrowUpRight, RefreshCw } from "lucide-react";
import {
  identifier,
  useRead,
  canCancel,
  amount,
  json,
  eligible,
  positive,
  format,
  units,
  gross,
  symbolPath,
  type Instrument,
  type Page,
  type Order,
  type Trade,
  type Quote,
} from "./api";
import {
  useDesk,
  Panel,
  Grid,
  Data,
  Pager,
  Status,
  Facts,
  Onboard,
  size,
} from "./ui";

export function Market() {
  const [query, search] = useState("");
  const [page, set] = useState(0);
  const q = useRead<Page<Instrument>>(
    "instruments?search=" +
      encodeURIComponent(query) +
      "&page=" +
      page +
      "&size=" +
      size,
  );
  return (
    <>
      <h1>Market watch</h1>
      <Panel
        title="Active instruments"
        action={<span className="sim">Simulated prices</span>}
      >
        <form
          className="search"
          onSubmit={(e) => {
            e.preventDefault();
            set(0);
            search(String(new FormData(e.currentTarget).get("search")).trim());
          }}
        >
          <input
            name="search"
            aria-label="Symbol or company"
            maxLength={150}
            placeholder="Search by symbol or company"
          />
          <button>
            <Search /> Search
          </button>
        </form>
        <Data q={q}>
          {(r) => (
            <>
              <Grid
                columns={[
                  "Symbol",
                  "Company",
                  "Type",
                  "Status",
                  "Simulated price",
                  "",
                ]}
                rows={r.content.map((s, i) => [
                  <Link className="symbol" to={"/market/" + s.id}>
                    <span data-tone={i % 4}>{s.symbol.slice(0, 2)}</span>
                    {s.symbol}
                  </Link>,
                  s.name,
                  s.instrumentType,
                  <Status value={s.status} />,
                  format(
                    s.currentPrice && gross(s.currentPrice, "1").gt(0)
                      ? s.currentPrice
                      : null,
                  ),
                  <Link to={"/market/" + s.id}>
                    View <ArrowUpRight />
                  </Link>,
                ])}
              />
              <Pager
                page={page}
                set={set}
                more={page + 1 < Number(r.totalPages)}
              />
            </>
          )}
        </Data>
      </Panel>
    </>
  );
}
export function Ticket() {
  const { id } = useParams();
  const q = useRead<Instrument>("instruments/" + encodeURIComponent(id!));
  return (
    <>
      <Link to="/market">← Market watch</Link>
      <Data q={q}>{(i) => <InstrumentView item={i} />}</Data>
    </>
  );
}
function InstrumentView({ item: i }: { item: Instrument }) {
  const { account, review, busy } = useDesk();
  const symbol = symbolPath.safeParse(i.symbol);
  const q = useRead<Quote>("market/quotes/" + symbol.data, symbol.success);
  const [side, choose] = useState("BUY");
  const [quantity, qty] = useState("");
  const [price, limit] = useState("");
  const valid =
    positive.safeParse(quantity).success && positive.safeParse(price).success;
  const total = valid ? gross(quantity, price) : null;
  const exceeds =
    side === "BUY" &&
    total &&
    (total.decimalPlaces() > 4 || total.gte("1000000000000000"));
  return (
    <>
      <h1>{i.symbol}</h1>
      <div className="pair detail">
        <Panel title={i.name} action={<Status value={i.status} />}>
          <p>
            {i.instrumentType} · Instrument #{i.id}
          </p>
          {symbol.success ? (
            <Data q={q}>
              {(quote) => (
                <>
                  <h1>{format(quote.price)}</h1>
                  <p>
                    {quote.priceSource} · {quote.quoteStatus}
                  </p>
                </>
              )}
            </Data>
          ) : (
            <p>Quote unavailable</p>
          )}
          <button
            className="ghost"
            disabled={!symbol.success || q.isFetching}
            onClick={() => q.refetch()}
          >
            <RefreshCw />
            Refresh quote
          </button>
        </Panel>
        {!account ? (
          <Onboard />
        ) : (
          <Panel title="Limit order">
            <p>CASH · {account.accountNumber}</p>
            {eligible(account) &&
            i.instrumentType === "STOCK" &&
            i.status === "ACTIVE" ? (
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  if (!total || exceeds) return;
                  review({
                    title: side + " LIMIT",
                    summary: [
                      i.symbol,
                      account.accountNumber,
                      units(quantity) + " × " + format(price),
                      "Estimated gross " + format(total.toFixed()),
                    ].join(" · "),
                    keyed: true,
                    path: "orders",
                    body: json({
                      accountId: identifier(account.id),
                      instrumentId: identifier(i.id),
                      orderType: "LIMIT",
                      orderSide: side,
                      quantity: amount(quantity),
                      price: amount(price),
                    }),
                  });
                }}
              >
                <div className="tabs">
                  {["BUY", "SELL"].map((s) => (
                    <button
                      type="button"
                      key={s}
                      aria-pressed={s === side}
                      onClick={() => choose(s)}
                    >
                      {s}
                    </button>
                  ))}
                </div>
                <label>
                  Quantity
                  <input
                    inputMode="decimal"
                    value={quantity}
                    onChange={(e) => qty(e.target.value)}
                  />
                </label>
                <label>
                  Limit price (INR)
                  <input
                    inputMode="decimal"
                    value={price}
                    onChange={(e) => limit(e.target.value)}
                  />
                </label>
                {exceeds ? (
                  <small role="alert">
                    BUY gross must fit 15 whole and 4 decimal digits.
                  </small>
                ) : (
                  <small>
                    Use positive numbers with up to four decimal places.
                  </small>
                )}
                <div className="line">
                  Estimated gross <b>{total ? format(total.toFixed()) : "—"}</b>
                </div>
                <button disabled={busy || !valid || !!exceeds}>
                  Review {side} LIMIT
                </button>
              </form>
            ) : (
              <p>
                Trading requires an active stock and an active CASH account.
              </p>
            )}
          </Panel>
        )}
      </div>
    </>
  );
}
export function Orders({ recent = false }: { recent?: boolean }) {
  const [page, set] = useState(0);
  const q = useRead<Page<Order>>(
    "orders/me?page=" + page + "&size=" + (recent ? 5 : size),
  );
  return (
    <Panel
      title={
        recent ? "Recent orders · All accounts" : "Order history · All accounts"
      }
      action={
        recent ? (
          <Link to="/orders">All orders →</Link>
        ) : (
          <Link to="/market">New order →</Link>
        )
      }
    >
      <Data q={q}>
        {(r) => (
          <>
            <Grid
              columns={[
                "Order",
                "Account",
                "Instrument",
                "Side",
                "Quantity",
                "Filled",
                "Open",
                "Cancelled",
                "Limit",
                "Status",
              ]}
              rows={r.content.map((o) => [
                <Link to={"/orders/" + o.id}>#{o.id}</Link>,
                o.accountId,
                <Link to={"/market/" + o.instrumentId}>#{o.instrumentId}</Link>,
                <Status value={o.orderSide} />,
                units(o.quantity),
                units(o.filledQuantity),
                units(o.remainingQuantity),
                units(o.cancelledQuantity),
                format(o.price),
                <Status value={o.status} />,
              ])}
            />
            {!recent && (
              <Pager
                page={page}
                set={set}
                more={page + 1 < Number(r.totalPages)}
              />
            )}
          </>
        )}
      </Data>
    </Panel>
  );
}
export function OrderDetail() {
  const { id } = useParams();
  const { busy, review } = useDesk();
  const q = useRead<Order>("orders/" + encodeURIComponent(id!));
  return (
    <>
      <Link to="/orders">← Orders</Link>
      <Data q={q}>
        {(o) => (
          <Panel title={"Order #" + o.id} action={<Status value={o.status} />}>
            <Facts
              items={{
                Account: o.accountId,
                Instrument: (
                  <Link to={"/market/" + o.instrumentId}>
                    #{o.instrumentId}
                  </Link>
                ),
                Type: o.orderSide + " " + o.orderType,
                "Limit price": format(o.price),
                Quantity: units(o.quantity),
                Filled: units(o.filledQuantity),
                Unsettled: units(o.committedUnsettledQuantity),
                Remaining: units(o.remainingQuantity),
                Cancelled: units(o.cancelledQuantity),
              }}
            />
            {canCancel(o) && (
              <button
                className="danger"
                disabled={busy}
                onClick={() =>
                  review({
                    title: "Cancel order",
                    summary:
                      "Order #" +
                      o.id +
                      " · Account #" +
                      o.accountId +
                      " · Cancel up to " +
                      units(o.remainingQuantity) +
                      " open units. Executions already committed remain in effect.",
                    body: "",
                    path: "orders/" + o.id + "/cancel",
                  })
                }
              >
                Cancel order
              </button>
            )}
          </Panel>
        )}
      </Data>
    </>
  );
}
export function Trades() {
  const [page, set] = useState(0);
  const q = useRead<Trade[]>("trades/me?page=" + page + "&size=" + size);
  return (
    <Panel title="Execution history · All accounts">
      <Data q={q}>
        {(rows) => (
          <>
            <Grid
              columns={[
                "Trade",
                "Order",
                "Instrument",
                "Side",
                "Quantity",
                "Price",
                "Total",
                "Executed",
                "Settlement",
              ]}
              rows={rows.map((t) => [
                <Link to={"/trades/" + t.id}>#{t.id}</Link>,
                <Link to={"/orders/" + t.orderId}>#{t.orderId}</Link>,
                t.instrumentId,
                t.side,
                units(t.quantity),
                format(t.price),
                format(t.totalAmount),
                t.executedAt.replace("T", " "),
                <Status value={t.settlementStatus} />,
              ])}
            />
            <Pager page={page} set={set} more={rows.length === size} />
          </>
        )}
      </Data>
    </Panel>
  );
}
export function TradeDetail() {
  const { id } = useParams();
  const q = useRead<Trade>("trades/" + encodeURIComponent(id!));
  return (
    <>
      <Link to="/trades">← Trades</Link>
      <Data q={q}>
        {(t) => (
          <Panel
            title={"Trade #" + t.id}
            action={<Status value={t.settlementStatus} />}
          >
            <Facts
              items={{
                Order: <Link to={"/orders/" + t.orderId}>#{t.orderId}</Link>,
                Instrument: t.instrumentId,
                Side: t.side,
                Quantity: units(t.quantity),
                Price: format(t.price),
                Total: format(t.totalAmount),
                Executed: t.executedAt.replace("T", " "),
                Status: t.status,
              }}
            />
          </Panel>
        )}
      </Data>
    </>
  );
}
