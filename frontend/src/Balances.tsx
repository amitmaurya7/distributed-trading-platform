import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowUpRight, Plus, Wallet, LockKeyhole, Layers } from "lucide-react";
import {
  amount,
  json,
  positive,
  eligible,
  format,
  units,
  useRead,
  type Account,
  type Holdings,
  type Summary,
  type Position,
  type Transaction,
} from "./api";
import {
  Data,
  Grid,
  Panel,
  Pager,
  size,
  Status,
  Facts,
  Profit,
  Onboard,
  useDesk,
} from "./ui";
import { Orders } from "./Trading";

function SummaryCards({ path }: { path: string }) {
  const query = useRead<Summary>(path + "/summary");
  return (
    <Data q={query}>
      {(s) => (
        <>
          <div className="stats">
            <article>
              <span>
                <Layers /> Holdings
              </span>
              <b>{s.positionCount}</b>
            </article>
            <article>
              <span>Invested cost</span>
              <b>{format(s.investedCost)}</b>
            </article>
            <article>
              <span>Simulated value</span>
              <b>{format(s.simulatedMarketValue)}</b>
            </article>
            <article>
              <span>Unrealized P&amp;L</span>
              <b>
                <Profit value={s.unrealizedPnL} />
              </b>
              <small>{format(s.unrealizedPnLPercentage, "%", true)}</small>
            </article>
          </div>
          <div className="caption">
            <Status value={s.valuationStatus} /> {s.valuedPositionCount} of{" "}
            {s.positionCount} positions priced · {s.distinctInstrumentCount}{" "}
            instruments
          </div>
          {s.valuationStatus === "PARTIAL" && (
            <p>
              Some prices are unavailable. Valued cost{" "}
              {format(s.valuedInvestedCost)} · Unvalued cost{" "}
              {format(s.unvaluedInvestedCost)}
            </p>
          )}
        </>
      )}
    </Data>
  );
}
function Balances({ account: a }: { account: Account }) {
  return (
    <div className="funds">
      <div>
        <span>
          <Wallet />
          Available balance
        </span>
        <strong>{format(a.availableBalance)}</strong>
      </div>
      <div>
        <span>
          <LockKeyhole />
          Blocked balance
        </span>
        <strong>{format(a.blockedBalance)}</strong>
      </div>
      <Link to="/wallet" className="button">
        Manage funds <ArrowUpRight />
      </Link>
    </div>
  );
}
const restricted = (
  <p role="status">Select an active CASH account for this operation.</p>
);
export function Dashboard() {
  const { profile, account } = useDesk();
  return (
    <>
      <div className="line">
        <div>
          <h1>Hello, {profile.firstName}</h1>
          <p>Your simulated trading overview</p>
        </div>
        <Link className="button" to="/market">
          Explore market <ArrowUpRight />
        </Link>
      </div>
      {account ? (
        <>
          <Balances account={account} />
          <div className="line">
            <h2>Portfolio overview</h2>
            <Link to="/portfolio">View portfolio →</Link>
          </div>
          {eligible(account) ? (
            <SummaryCards path={"portfolio/accounts/" + account.id} />
          ) : (
            restricted
          )}
          <Orders recent />
        </>
      ) : (
        <Onboard />
      )}
    </>
  );
}
export function AccountPage() {
  const { profile, accounts, account, select, review, busy } = useDesk();
  const q = useRead<Account>("accounts/" + account?.id, !!account);
  return (
    <>
      <h1>Account &amp; profile</h1>
      <Panel title="Personal details">
        <Facts
          items={{
            Name: profile.firstName + " " + (profile.lastName ?? ""),
            Email: profile.email,
          }}
        />
      </Panel>
      <Panel
        title="Trading accounts"
        action={
          <button
            disabled={busy}
            onClick={() =>
              review({
                title: "Create CASH account",
                summary:
                  "Open a new simulated trading account for " +
                  profile.firstName,
                path: "accounts",
                body: json({ accountType: "CASH" }),
              })
            }
          >
            <Plus />
            Create CASH account
          </button>
        }
      >
        <Grid
          columns={[
            "Account",
            "Type",
            "Status",
            "Available",
            "Blocked",
            "Selection",
          ]}
          rows={accounts.map((a) => [
            a.accountNumber,
            a.accountType,
            <Status value={a.status} />,
            format(a.availableBalance),
            format(a.blockedBalance),
            <button
              disabled={busy || a.id === account?.id}
              className="ghost"
              onClick={() => select(a.id)}
            >
              {a.id === account?.id ? "Selected" : "Select"}
            </button>,
          ])}
        />
      </Panel>
      {account && <Data q={q}>{(a) => <Balances account={a} />}</Data>}
    </>
  );
}
export function WalletPage() {
  const { account: a, review, busy } = useDesk();
  const [mode, setMode] = useState("deposit");
  const [value, setValue] = useState("");
  const [page, set] = useState(0);
  const q = useRead<Transaction[]>(
    "accounts/" + a?.id + "/transactions?page=" + page + "&size=" + size,
    !!a,
  );
  if (!a) return <Onboard />;
  const valid = positive.safeParse(value);
  return (
    <>
      <h1>Simulated wallet</h1>
      <Balances account={a} />
      <Panel title="Transfer simulated funds">
        {eligible(a) ? (
          <form
            onSubmit={(e) => {
              e.preventDefault();
              if (valid.success)
                review({
                  title: mode === "deposit" ? "Deposit" : "Withdraw",
                  summary: format(value) + " · CASH " + a.accountNumber,
                  path: "accounts/" + a.id + "/" + mode,
                  keyed: true,
                  body: json({ amount: amount(value) }),
                });
            }}
          >
            <div className="tabs">
              {["deposit", "withdraw"].map((m) => (
                <button
                  key={m}
                  type="button"
                  aria-pressed={m === mode}
                  onClick={() => {
                    setMode(m);
                    setValue("");
                  }}
                >
                  {m === "deposit" ? "Deposit" : "Withdraw"}
                </button>
              ))}
            </div>
            <label>
              Amount (INR)
              <input
                inputMode="decimal"
                value={value}
                onChange={(e) => setValue(e.target.value)}
                placeholder="0.00"
              />
            </label>
            {value && !valid.success && (
              <small role="alert">{valid.error.issues[0].message}</small>
            )}
            <button disabled={!valid.success || busy}>Review {mode}</button>
          </form>
        ) : (
          restricted
        )}
      </Panel>
      <Panel title="Transaction history">
        <Data q={q}>
          {(rows) => (
            <>
              <Grid
                columns={[
                  "Recorded",
                  "Type",
                  "Amount",
                  "Balance after",
                  "Status",
                ]}
                rows={rows.map((t) => [
                  t.createdAt.replace("T", " "),
                  t.type,
                  format(t.amount),
                  format(t.balanceAfter),
                  <Status value={t.status} />,
                ])}
              />
              <Pager page={page} set={set} more={rows.length === size} />
            </>
          )}
        </Data>
      </Panel>
    </>
  );
}
export function Portfolio() {
  const { account } = useDesk();
  const [all, toggle] = useState(false);
  const [page, set] = useState(0);
  const path = all ? "portfolio/me" : "portfolio/accounts/" + account?.id;
  const enabled = !!account && (all || eligible(account));
  const q = useRead<Holdings>(
    path + "?page=" + page + "&size=" + size,
    enabled,
  );
  if (!account) return <Onboard />;
  return (
    <>
      <div className="line">
        <h1>Portfolio</h1>
        <div className="tabs">
          {["Selected account", "All accounts"].map((v, i) => (
            <button
              key={v}
              aria-pressed={all === !!i}
              onClick={() => {
                toggle(!!i);
                set(0);
              }}
            >
              {v}
            </button>
          ))}
        </div>
      </div>
      {enabled ? (
        <>
          <SummaryCards path={path} />
          <Panel title="Holdings">
            <Data q={q}>
              {(r) => (
                <>
                  <Grid
                    columns={[
                      "Symbol",
                      "Account",
                      "Owned",
                      "Available",
                      "Blocked",
                      "Average",
                      "Invested",
                      "Value",
                      "Unrealized P&L",
                      "Quote",
                    ]}
                    rows={r.content.map((p) => [
                      <Link
                        to={"/portfolio/" + p.accountId + "/" + p.instrumentId}
                      >
                        {p.symbol}
                      </Link>,
                      p.accountId,
                      units(p.totalQuantity),
                      units(p.availableQuantity),
                      units(p.blockedQuantity),
                      format(p.averagePrice),
                      format(p.investedCost),
                      format(p.simulatedMarketValue),
                      <Profit value={p.unrealizedPnL} />,
                      <Status value={p.quoteStatus} />,
                    ])}
                  />
                  <Pager page={page} set={set} more={r.hasNext} />
                </>
              )}
            </Data>
          </Panel>
        </>
      ) : (
        restricted
      )}
    </>
  );
}
export function PositionDetail() {
  const { accountId, id } = useParams();
  const q = useRead<Position>(
    "portfolio/accounts/" +
      encodeURIComponent(accountId!) +
      "/holdings/" +
      encodeURIComponent(id!),
  );
  return (
    <>
      <Link to="/portfolio">← Portfolio</Link>
      <Data q={q}>
        {(p) => (
          <Panel
            title={p.symbol + " · Account #" + p.accountId}
            action={<Status value={p.quoteStatus} />}
          >
            <Facts
              items={{
                Owned: units(p.totalQuantity),
                Available: units(p.availableQuantity),
                Blocked: units(p.blockedQuantity),
                "Average price": format(p.averagePrice),
                "Simulated quote": format(p.currentPrice),
                "Invested cost": format(p.investedCost),
                "Simulated value": format(p.simulatedMarketValue),
                "Unrealized P&L": <Profit value={p.unrealizedPnL} />,
                Return: format(p.unrealizedPnLPercentage, "%", true),
              }}
            />
          </Panel>
        )}
      </Data>
    </>
  );
}
