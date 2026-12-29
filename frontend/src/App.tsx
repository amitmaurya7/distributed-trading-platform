import { useCallback, useEffect, useState, useRef } from "react";
import {
  QueryClient,
  QueryClientProvider,
  useQueryClient,
  useIsFetching,
} from "@tanstack/react-query";
import {
  Routes,
  Route,
  NavLink,
  Navigate,
  useNavigate,
  useLocation,
} from "react-router-dom";
import {
  LayoutDashboard,
  ChartNoAxesCombined,
  ClipboardList,
  ArrowRightLeft,
  ChartPie,
  Wallet,
  UserRound,
  LogOut,
  RefreshCw,
  Menu,
  X,
} from "lucide-react";
import { Api, ApiError, useRead, type Account } from "./api";
import { Desk, Logo, Modal, type Intent } from "./ui";
import { Auth, type Session } from "./Auth";
import {
  Dashboard,
  Portfolio,
  PositionDetail,
  AccountPage,
  WalletPage,
} from "./Balances";
import {
  Market,
  Ticket,
  Orders,
  OrderDetail,
  Trades,
  TradeDetail,
} from "./Trading";

export default function App() {
  const [session, set] = useState<Session>();
  const [expired, flag] = useState(false);
  const expire = useCallback(() => {
    set(undefined);
    flag(true);
  }, []);
  useEffect(() => {
    if (!session) return;
    const timer = setTimeout(expire, session.expires - Date.now());
    return () => clearTimeout(timer);
  }, [expire, session]);
  if (!session)
    return (
      <Routes>
        <Route
          path="/login"
          element={<Auth expired={expired} start={set} expire={expire} />}
        />
        <Route path="*" element={<Navigate to="/login" replace />} />
      </Routes>
    );
  return (
    <Workspace
      session={session}
      logout={() => {
        set(undefined);
        flag(false);
      }}
    />
  );
}

function Workspace({
  session,
  logout,
}: {
  session: Session;
  logout: () => void;
}) {
  const [cache] = useState(
    () =>
      new QueryClient({
        defaultOptions: {
          queries: { retry: false, refetchOnWindowFocus: false },
          mutations: { retry: false },
        },
      }),
  );
  useEffect(() => () => cache.clear(), [cache]);
  return (
    <Api.Provider value={session.request}>
      <QueryClientProvider client={cache}>
        <Shell session={session} logout={logout} />
      </QueryClientProvider>
    </Api.Provider>
  );
}

const links = [
  ["/", "Dashboard", LayoutDashboard],
  ["/market", "Market watch", ChartNoAxesCombined],
  ["/orders", "Orders", ClipboardList],
  ["/trades", "Trades", ArrowRightLeft],
  ["/portfolio", "Portfolio", ChartPie],
  ["/wallet", "Wallet", Wallet],
  ["/account", "Account", UserRound],
] as const;

type Operation = Intent & { key?: string; uncertain?: boolean };
function Shell({ session, logout }: { session: Session; logout: () => void }) {
  const { profile, request } = session;
  const accounts = useRead<Account[]>("accounts/me");
  const list = accounts.data ?? [];
  const [selected, select] = useState("");
  const account = list.find((a) => a.id === selected) ?? list[0];
  const [menu, open] = useState(false);
  const [intent, review] = useState<Operation>();
  const [dialog, show] = useState(false);
  const [notice, notify] = useState("");
  const [sending, send] = useState(false);
  const lock = useRef(false);
  const cache = useQueryClient();
  const navigate = useNavigate();
  const location = useLocation();
  const fetching = useIsFetching();
  async function confirm() {
    if (!intent || lock.current) return;
    lock.current = true;
    send(true);
    notify("");
    let refresh = true;
    const op = {
      ...intent,
      key: intent.key ?? (intent.keyed ? crypto.randomUUID() : undefined),
    };
    try {
      const result = await request<{ id: string; status: string }>(op.path, op);
      review(undefined);
      notify(op.title + " · " + result.status);
      if (op.path === "orders") navigate("/orders/" + result.id);
      if (op.path === "accounts") select(result.id);
    } catch (e) {
      const err = e as ApiError;
      refresh = err.status !== 429 && err.status !== 401;
      if (!err.status || err.status >= 500 || op.uncertain) {
        review({ ...op, uncertain: true });
      } else review(undefined);
      notify(err.message);
    } finally {
      show(false);
      if (refresh) await cache.invalidateQueries();
      lock.current = false;
      send(false);
    }
  }
  const title = links.find(
    ([to]) => location.pathname.split("/")[1] === to.slice(1),
  )?.[1];
  const busy = !!intent || sending;
  return (
    <Desk.Provider
      value={{
        accounts: list,
        account,
        select,
        profile,
        busy,
        review: (op) => {
          review(op);
          show(true);
        },
      }}
    >
      <div className="shell">
        <aside className={menu ? "open" : ""}>
          <Logo />
          <small>WORKSPACE</small>
          <nav>
            {links.map(([to, label, Icon]) => (
              <NavLink key={to} to={to} onClick={() => open(false)}>
                <Icon />
                {label}
              </NavLink>
            ))}
          </nav>
          <div className="user">
            <span className="avatar">{profile.firstName[0]}</span>
            <b>{profile.firstName}</b>
            <button
              aria-label="Sign out"
              className="ghost"
              disabled={sending}
              onClick={logout}
            >
              <LogOut />
            </button>
          </div>
        </aside>
        <div className="workspace">
          <header>
            <button
              className="ghost mobile"
              aria-label="Navigation"
              aria-expanded={menu}
              onClick={() => open(!menu)}
            >
              {menu ? <X /> : <Menu />}
            </button>
            <strong>{title}</strong>
            <span className="sim">Simulation</span>
            {account && (
              <select
                aria-label="Trading account"
                value={account.id}
                disabled={busy}
                onChange={(e) => select(e.target.value)}
              >
                {list.map((a) => (
                  <option key={a.id} value={a.id}>
                    {a.accountType} · {a.accountNumber} · {a.status}
                  </option>
                ))}
              </select>
            )}
            <button
              aria-label="Refresh data"
              className="ghost"
              disabled={!!fetching || sending}
              onClick={() => cache.invalidateQueries()}
            >
              <RefreshCw />
            </button>
            <button
              aria-label="Log out"
              className="ghost mobile"
              disabled={sending}
              onClick={logout}
            >
              <LogOut />
            </button>
          </header>
          <main className="content">
            {notice && (
              <div className="notice" role="status">
                {notice}
                <button
                  className="ghost"
                  aria-label="Dismiss"
                  onClick={() => notify("")}
                >
                  <X />
                </button>
              </div>
            )}
            {intent?.uncertain && (
              <section role="alert">
                <h2>Outcome uncertain</h2>
                <p>
                  {intent.title} · {intent.summary}
                </p>
                <p>
                  Check the refreshed records. A similar entry does not prove
                  the result. Reloading or signing out loses this attempt.
                </p>
                <div className="actions">
                  {intent.key && (
                    <button disabled={sending} onClick={() => show(true)}>
                      Review exact retry
                    </button>
                  )}
                  <button
                    disabled={sending}
                    className="ghost"
                    onClick={() => review(undefined)}
                  >
                    I’ve checked · dismiss attempt
                  </button>
                </div>
              </section>
            )}
            {accounts.isPending ? (
              <p role="status">Loading accounts…</p>
            ) : accounts.isError ? (
              <p role="alert">{accounts.error.message}</p>
            ) : location.pathname
                .split("/")
                .slice(2)
                .some((part) => part && !/^[1-9][0-9]{0,18}$/.test(part)) ? (
              <p role="alert">Invalid resource identifier.</p>
            ) : (
              <Routes>
                <Route path="/" element={<Dashboard />} />
                <Route path="/account" element={<AccountPage />} />
                <Route
                  path="/wallet"
                  element={<WalletPage key={account?.id} />}
                />
                <Route path="/market" element={<Market />} />
                <Route
                  path="/market/:id"
                  element={<Ticket key={location.pathname + account?.id} />}
                />
                <Route path="/orders" element={<Orders />} />
                <Route path="/orders/:id" element={<OrderDetail />} />
                <Route path="/trades" element={<Trades />} />
                <Route path="/trades/:id" element={<TradeDetail />} />
                <Route
                  path="/portfolio"
                  element={<Portfolio key={account?.id} />}
                />
                <Route
                  path="/portfolio/:accountId/:id"
                  element={<PositionDetail />}
                />
                <Route path="*" element={<Navigate to="/" replace />} />
              </Routes>
            )}
          </main>
        </div>
      </div>
      {dialog && intent && (
        <Modal
          title={intent.title}
          close={() => {
            if (!sending) {
              show(false);
              if (!intent.uncertain) review(undefined);
            }
          }}
        >
          <p className="summary">{intent.summary}</p>
          <p>
            Simulated trading only.{" "}
            {intent.uncertain
              ? "Retry the identical request with its original key."
              : "Review the details before confirming."}
          </p>
          <button onClick={confirm} disabled={sending}>
            {sending
              ? "Submitting…"
              : intent.uncertain
                ? "Retry same request"
                : "Confirm " + intent.title}
          </button>
        </Modal>
      )}
    </Desk.Provider>
  );
}
