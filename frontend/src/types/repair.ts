export interface Vehicle {
  id?: number;
  licensePlate?: string;
  state?: string;
  vin?: string;
  make?: string;
  model?: string;
  year?: number;
  carImageUrl?: string;
  /** Most recent odometer reading. Optional. */
  mileage?: number;
  customer?: Customer;
  isComeback?: boolean;
}

export interface Customer {
  id?: number;
  fullName: string;
  phone?: string;
  email?: string;
  notes?: string;
}

export interface Technician {
  id: number;
  fullName: string;
  phone?: string;
  hiredOn?: string;
  isActive: boolean;
  /** The account behind this name, if they have one. */
  userId?: number | null;
  /** That account's role. Absent means no login - see AccountService.withRoles. */
  role?: string | null;
  /** Whether that account can still sign in. Null when there is no account. */
  accountActive?: boolean | null;
}

export interface ServiceType {
  id: number;
  name: string;
  defaultSeverity: number;
  isActive: boolean;
}

/** One priced row on a ticket. The invoice is the sum of these plus labor. */
export interface LineItem {
  id?: number;
  description: string;
  unitPrice: number;
  quantity: number;
  vendor?: string;
  position?: number;
}

export interface VehicleRepair {
  id?: number;
  customerName: string;
  /** The customer's number, optional. Lives on the customer, not the ticket. */
  customerPhone?: string;
  vehicle?: Vehicle;
  serviceType: string;
  severity: number;
  entryDate: string;
  expectedCompletionDate: string;
  status: "PENDING" | "IN_PROGRESS" | "READY_FOR_INVOICE" | "COMPLETED";
  assignedWorker: string;
  /**
   * A technician on it does unbilled work (Alex, V23): the ticket finishes as
   * COMPLETED, skips READY_FOR_INVOICE and never appears on the Invoices page.
   */
  skipsInvoice?: boolean;
  actualCompletionDate: string;
  priorityScore?: number;
  notes?: string;

  // Priced rows. Absent on a shop-floor account - the API withholds them.
  lineItems?: LineItem[];
  billingType?: "RETAIL" | "WHOLESALE";
  /** Computed server-side: line items + labor, or the legacy sum on old tickets. */
  invoiceTotal?: number;

  // Legacy pricing. Kept so tickets written before line items still total
  // correctly; nothing new should write these.
  retailPrice?: number;
  laborPrice?: number;
  includeRetail?: boolean;
  includeLabor?: boolean;

  // Normalized data the backend now also sends. Nothing reads these yet -
  // they're what the comma strings above will eventually be replaced with.
  customer?: Customer;
  services?: ServiceType[];
  technicians?: Technician[];
}

/** One change to a ticket, from GET /api/activity. */
export interface TicketActivity {
  id: number;
  ticketId: number | null;
  ticketLabel: string;
  actor: string;
  action:
    | "CREATED"
    | "STATUS"
    | "SEVERITY"
    | "ASSIGNED"
    | "SERVICES"
    | "PRICING"
    | "NOTES"
    | "PARTS"
    | "DUE_DATE"
    | "CUSTOMER"
    | "DELETED"
    | "LINE_ITEMS"
    | "BILLING_TYPE"
    | "COMEBACK"
    | "INVOICED"
    | "MILEAGE"
    | "PHONE";
  detail: string | null;
  createdAt: string;
}
