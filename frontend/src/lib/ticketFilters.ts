import type { VehicleRepair } from "../types/repair";

/**
 * Local YYYY-MM-DD, `offsetDays` from today. Deliberately not toISOString(),
 * which returns the UTC date and rolls over to tomorrow at 8pm Eastern.
 */
export const localISODate = (offsetDays = 0): string => {
  const d = new Date();
  d.setDate(d.getDate() + offsetDays);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(
    2,
    "0",
  )}-${String(d.getDate()).padStart(2, "0")}`;
};

/** 2026-10-05 -> 10/05/2026. Anything that is not a plain ISO date is left alone. */
export const usDate = (iso?: string | null): string => {
  if (!iso) return "";
  const [y, m, d] = iso.split("-");
  return y && m && d ? `${m}/${d}/${y}` : iso;
};

const MONTHS = [
  "January",
  "February",
  "March",
  "April",
  "May",
  "June",
  "July",
  "August",
  "September",
  "October",
  "November",
  "December",
];

/**
 * "2026-09-19" -> "September 2026".
 *
 * Splits the string rather than parsing it: a bare ISO date is UTC midnight, so
 * `new Date()` renders it as the previous day anywhere west of Greenwich - and
 * on the 1st of a month that files a ticket under the wrong heading.
 */
export const monthLabel = (iso?: string | null): string => {
  if (!iso) return "Undated";
  const [year, month] = iso.split("-");
  const name = MONTHS[Number(month) - 1];
  return name ? `${name} ${year}` : "Undated";
};

/** Money, rendered one way everywhere. Grouped, two decimals, zero is still a number. */
/**
 * A phone number as the shop writes it: (301)-123-1234.
 *
 * Derived from the digits every time, so it is idempotent - running it over an
 * already-formatted number gives the same answer, which lets the input, the
 * payload and the display all call it without caring what they were handed.
 * Formats progressively so it can be typed into, and keeps whatever partial
 * number has been entered rather than rejecting it.
 */
export const phone = (raw?: string | null): string => {
  const d = (raw ?? "").replace(/\D/g, "").slice(0, 10);
  if (d.length <= 3) return d;
  if (d.length <= 6) return `(${d.slice(0, 3)})-${d.slice(3)}`;
  return `(${d.slice(0, 3)})-${d.slice(3, 6)}-${d.slice(6)}`;
};

/** Thousands separators, for an odometer reading. Blank stays blank. */
export const miles = (raw?: string | number | null): string => {
  const d = String(raw ?? "").replace(/\D/g, "");
  return d ? Number(d).toLocaleString() : "";
};

export const money = (n?: number | null): string =>
  `$${(n ?? 0).toLocaleString("en-US", {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  })}`;

/**
 * Every way someone might type a ticket's dates: the ISO form, the US form with
 * and without leading zeros, and the month by name. Covers all three dates a
 * ticket carries, so one box answers "september", "2026" and "9/19/2026".
 */
const dateTerms = (r: VehicleRepair): string => {
  const forms: string[] = [];
  for (const iso of [
    r.entryDate,
    r.expectedCompletionDate,
    r.actualCompletionDate,
  ]) {
    if (!iso) continue;
    const us = usDate(iso);
    forms.push(iso, us, us.replace(/\b0/g, ""), monthLabel(iso));
  }
  return forms.join(" ").toLowerCase();
};

/**
 * The search behind every ticket list. Lived inline and identically in the
 * queue, pricing and history pages until the date terms were added and the
 * three copies started to drift.
 */
export const matchesSearch = (r: VehicleRepair, term: string): boolean => {
  const q = term.trim().toLowerCase();
  if (!q) return true;
  return (
    !!r.customerName?.toLowerCase().includes(q) ||
    !!r.vehicle?.licensePlate?.toLowerCase().includes(q) ||
    !!r.vehicle?.vin?.toLowerCase().includes(q) ||
    !!r.vehicle?.make?.toLowerCase().includes(q) ||
    !!r.vehicle?.model?.toLowerCase().includes(q) ||
    !!r.assignedWorker?.toLowerCase().includes(q) ||
    !!r.serviceType?.toLowerCase().includes(q) ||
    dateTerms(r).includes(q)
  );
};

export const technicianList = (r: VehicleRepair): string[] =>
  (r.assignedWorker ?? "")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);

export const partsSubtotal = (r: VehicleRepair): number =>
  (r.lineItems ?? []).reduce(
    (sum, li) => sum + (li.unitPrice || 0) * (li.quantity || 0),
    0,
  );

/**
 * Line items are the invoice. Tickets written before them fall back to the old
 * include-flag sum, so no historic total changes. Mirrors
 * VehicleRepair.getInvoiceTotal on the backend - keep the two in step.
 */
export const invoiceTotal = (r: VehicleRepair): number =>
  (r.lineItems?.length ?? 0) > 0
    ? partsSubtotal(r) + (r.laborPrice || 0)
    : (r.includeRetail ? r.retailPrice || 0 : 0) +
      (r.includeLabor ? r.laborPrice || 0 : 0);

/**
 * The repair is finished. Covers the invoiced cars and the ones still waiting on
 * paperwork alike: actualCompletionDate is stamped at READY_FOR_INVOICE, so both
 * carry a date and neither needs any more work in the shop.
 */
export const isFinished = (r: VehicleRepair) =>
  r.status === "COMPLETED" || r.status === "READY_FOR_INVOICE";

/**
 * There is still work to do on this car.
 *
 * A car marked ready for invoice is deliberately NOT active: the repair is done,
 * nothing the shop does moves it along, and it must not read as overdue, due
 * today, or unassigned. It stays visible in the queue regardless - ActiveQueue
 * filters on COMPLETED directly, because the car may well still be on the lot.
 */
export const isActive = (r: VehicleRepair) => !isFinished(r);

/**
 * The work is done and the invoice is not written yet. This is the bookkeeper's
 * whole worklist, and the reason the shop stopped needing a verbal handoff.
 */
export const isReadyForInvoice = (r: VehicleRepair) =>
  r.status === "READY_FOR_INVOICE";

export const isOverdue = (r: VehicleRepair, today = localISODate()) =>
  isActive(r) && !!r.expectedCompletionDate && r.expectedCompletionDate < today;

export const isDueOn = (r: VehicleRepair, date: string) =>
  isActive(r) && r.expectedCompletionDate === date;

export const isUnassigned = (r: VehicleRepair) =>
  isActive(r) && technicianList(r).length === 0;

/**
 * Finished but never priced: revenue that otherwise only shows up in History.
 * A no-invoice ticket is unpriced on purpose, so it is not missing revenue.
 */
export const isUnbilled = (r: VehicleRepair) =>
  r.status === "COMPLETED" && !r.skipsInvoice && invoiceTotal(r) === 0;

/**
 * A comeback: a car the shop says it has seen before. Deliberately not derived
 * from ticket count - the shop assigns this, and a flag that a derived rule can
 * override is a flag that appears broken when you switch it off.
 */
export const isComeback = (r: VehicleRepair): boolean =>
  r.vehicle?.isComeback === true;

/** Whole days between the due date and today (positive when late). */
export const daysLate = (r: VehicleRepair, today = localISODate()): number =>
  Math.round(
    (Date.parse(today) - Date.parse(r.expectedCompletionDate)) / 86_400_000,
  );

/**
 * How long the car has been with us, in whole days. Same date arithmetic as
 * `daysLate`: both ends are UTC midnight, so there is no partial-day drift.
 */
export const daysInShop = (
  r: VehicleRepair,
  today = localISODate(),
): number | null =>
  r.entryDate
    ? Math.max(
        0,
        Math.round((Date.parse(today) - Date.parse(r.entryDate)) / 86_400_000),
      )
    : null;

export const vehicleLabel = (r: VehicleRepair): string =>
  [r.vehicle?.year, r.vehicle?.make, r.vehicle?.model]
    .filter(Boolean)
    .join(" ") || "Vehicle";

export interface TicketFilter {
  label: string;
  matches: (r: VehicleRepair) => boolean;
}

/**
 * Filters addressable as `?filter=...`, so a dashboard card can link to exactly
 * the tickets it counts. Returns null for a missing or unknown value.
 */
export const parseTicketFilter = (
  param: string | null,
): TicketFilter | null => {
  if (!param) return null;
  const today = localISODate();
  const tomorrow = localISODate(1);

  if (param.startsWith("tech:")) {
    const name = param.slice("tech:".length);
    return {
      label: `Assigned to ${name}`,
      matches: (r) =>
        isActive(r) &&
        technicianList(r).some((t) => t.toLowerCase() === name.toLowerCase()),
    };
  }

  switch (param) {
    case "due-soon":
      return {
        label: "Overdue or due by tomorrow",
        matches: (r) =>
          isActive(r) &&
          !!r.expectedCompletionDate &&
          r.expectedCompletionDate <= tomorrow,
      };
    case "overdue":
      return { label: "Overdue", matches: (r) => isOverdue(r, today) };
    case "due-today":
      return { label: "Due today", matches: (r) => isDueOn(r, today) };
    case "due-tomorrow":
      return { label: "Due tomorrow", matches: (r) => isDueOn(r, tomorrow) };
    case "unassigned":
      return { label: "Unassigned", matches: isUnassigned };
    case "pending":
      return { label: "Pending", matches: (r) => r.status === "PENDING" };
    case "in-progress":
      return {
        label: "In progress",
        matches: (r) => r.status === "IN_PROGRESS",
      };
    case "ready-for-invoice":
      return { label: "Ready for invoice", matches: isReadyForInvoice };
    case "unbilled":
      return { label: "Completed but not billed", matches: isUnbilled };
    case "comeback":
      return { label: "Comebacks", matches: isComeback };
    case "critical":
      return {
        label: "Critical pending (level 4-5)",
        matches: (r) => r.status === "PENDING" && r.severity >= 4,
      };
    default:
      return null;
  }
};
