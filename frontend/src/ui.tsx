import {
  createContext,
  useContext,
  useRef,
  useEffect,
  type ReactNode,
} from "react";
import { ArrowLeft, ArrowRight, Orbit, X } from "lucide-react";
import type { UseQueryResult } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { format, type Profile, type Account } from "./api";

export type Intent = {
  title: string;
  summary: string;
  path: string;
  body: string;
  keyed?: boolean;
};
export const Desk = createContext<{
  profile: Profile;
  account?: Account;
  accounts: Account[];
  select: (id: string) => void;
  review: (intent: Intent) => void;
  busy: boolean;
}>(null!);
export const useDesk = () => useContext(Desk);
export function Logo() {
  return (
    <strong className="logo">
      <Orbit size={32} />
      Orbit
    </strong>
  );
}
export function Status({ value }: { value: string }) {
  return (
    <span className="badge" data-state={value}>
      {value.replaceAll("_", " ")}
    </span>
  );
}
export function Profit({ value }: { value: string | null }) {
  return (
    <span className={value?.startsWith("-") ? "loss" : "gain"}>
      {format(value, "₹", true)}
    </span>
  );
}
export function Data<T>({
  q,
  children,
}: {
  q: UseQueryResult<T>;
  children: (v: T) => ReactNode;
}) {
  if (q.isError) return <div role="alert">{q.error.message}</div>;
  if (q.isPending) return <p role="status">Loading…</p>;
  return <>{children(q.data)}</>;
}
export function Empty({ children }: { children: ReactNode }) {
  return <p className="empty">{children}</p>;
}
export function Panel({
  title,
  action,
  children,
}: {
  title: string;
  action?: ReactNode;
  children: ReactNode;
}) {
  return (
    <section>
      <div className="line">
        <h2>{title}</h2>
        {action}
      </div>
      {children}
    </section>
  );
}
export function Facts({ items }: { items: Record<string, ReactNode> }) {
  return (
    <dl>
      {Object.entries(items).map(([k, v]) => (
        <div key={k}>
          <dt>{k}</dt>
          <dd>{v}</dd>
        </div>
      ))}
    </dl>
  );
}
export function Grid({
  columns,
  rows,
}: {
  columns: string[];
  rows: ReactNode[][];
}) {
  return rows.length ? (
    <div className="scroll" tabIndex={0}>
      <table>
        <thead>
          <tr>
            {columns.map((c) => (
              <th key={c}>{c}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={i}>
              {row.map((cell, j) => (
                <td key={j}>{cell}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  ) : (
    <Empty>No records to show.</Empty>
  );
}
export const size = 10;
export function Pager({
  page,
  set,
  more,
}: {
  page: number;
  set: (n: number) => void;
  more: boolean;
}) {
  return (
    <div className="pager">
      <button className="ghost" disabled={!page} onClick={() => set(page - 1)}>
        <ArrowLeft /> Previous
      </button>
      Page {page + 1}
      <button
        className="ghost"
        disabled={!more || page >= 10000}
        onClick={() => set(page + 1)}
      >
        Next <ArrowRight />
      </button>
    </div>
  );
}
export function Onboard() {
  return (
    <Panel title="Start your simulation">
      <p>
        Create a CASH account to add simulated funds and place limit orders.
      </p>
      <Link className="button" to="/account">
        Set up account <ArrowRight />
      </Link>
    </Panel>
  );
}
export function Modal({
  title,
  children,
  close,
}: {
  title: string;
  children: ReactNode;
  close: () => void;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const el = ref.current!;
    el.showModal();
    return () => el.close();
  }, []);
  return (
    <dialog
      aria-label={title}
      ref={ref}
      onCancel={(e) => {
        e.preventDefault();
        close();
      }}
    >
      <div className="line">
        <h2>{title}</h2>
        <button aria-label="Close" className="ghost" onClick={close}>
          <X />
        </button>
      </div>
      {children}
    </dialog>
  );
}
