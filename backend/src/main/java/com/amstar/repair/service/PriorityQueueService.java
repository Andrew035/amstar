package com.amstar.repair.service;

import com.amstar.repair.model.TicketLineItem;
import com.amstar.repair.model.TicketStatus;
import com.amstar.repair.model.Vehicle;
import com.amstar.repair.model.VehicleRepair;
import com.amstar.repair.repository.VehicleRepairRepository;
import com.amstar.repair.repository.VehicleRepository;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PriorityQueueService {
  private final VehicleRepairRepository repository;
  private final VehicleLookupService lookupService;
  private final TicketAssemblyService assembly;
  private final ActivityService activity;
  private final VehicleRepository vehicles;

  public PriorityQueueService(
      VehicleRepairRepository repository,
      VehicleLookupService lookupService,
      TicketAssemblyService assembly,
      ActivityService activity,
      VehicleRepository vehicles) {
    this.repository = repository;
    this.lookupService = lookupService;
    this.assembly = assembly;
    this.activity = activity;
    this.vehicles = vehicles;
  }

  public double calculatePriorityScore(VehicleRepair repair) {
    LocalDate today = LocalDate.now();

    Long daysInSystem = ChronoUnit.DAYS.between(repair.getEntryDate(), today);
    Long daysUntilDue = ChronoUnit.DAYS.between(today, repair.getExpectedCompletionDate());

    // Dynamic Priority Calculation Formula
    double severityWeight = repair.getSeverity() * 20.0;
    double ageWeight = daysInSystem * 2.0;
    double urgencyWeight = Math.max(0, 50.0 - (daysUntilDue * 5.0));

    return severityWeight + ageWeight + urgencyWeight;
  }

  public List<VehicleRepair> getPrioritizedQueue() {
    List<VehicleRepair> activeRepairs = repository.findAll();

    for (VehicleRepair repair : activeRepairs) {
      repair.setPriorityScore(calculatePriorityScore(repair));
    }

    // Sort descending by priority score (Highest score = Highest priority)
    activeRepairs.sort(Comparator.comparingDouble(VehicleRepair::getPriorityScore).reversed());

    return activeRepairs;
  }

  @Transactional
  public VehicleRepair createRepair(VehicleRepair repair) {
    // A create always inserts. With a non-null id, repository.save() takes
    // em.merge() and silently UPDATEs that ticket instead - overwriting its
    // notes and pricing and deleting its line items through orphanRemoval.
    // Same guard as addTechnician and updateLineItems below.
    repair.setId(null);

    if (repair.getEntryDate() == null) {
      repair.setEntryDate(LocalDate.now());
    }
    if (repair.getStatus() == null) {
      repair.setStatus(TicketStatus.PENDING);
    }
    if (!TicketStatus.isValid(repair.getStatus())) {
      throw new IllegalArgumentException("Status must be one of " + TicketStatus.ALL);
    }
    // Derive, never accept: actual_completion_date means when the repair
    // finished (V17), so intake does not get to pick it. Mirrors the stamping
    // in updateRepairStatus and tickets_completion_matches_status.
    boolean finished =
        TicketStatus.COMPLETED.equals(repair.getStatus())
            || TicketStatus.READY_FOR_INVOICE.equals(repair.getStatus());
    repair.setActualCompletionDate(finished ? LocalDate.now() : null);

    // Intercept the repair to fetch the car image and details before saving
    lookupService.enrichVehicleData(repair);

    // Resolve the inbound comma strings into customer / vehicle / join rows
    assembly.assemble(repair);
    repair.setStatus(skipInvoiceIfNeeded(repair, repair.getStatus()));

    VehicleRepair saved = repository.save(repair);
    activity.record(saved, "CREATED", saved.getServiceType());
    return saved;
  }

  @Transactional
  public boolean updateRepairStatus(Long id, String newStatus) {
    return repository
        .findById(id)
        .map(
            repair -> {
              String oldStatus = repair.getStatus();
              String status = skipInvoiceIfNeeded(repair, newStatus);
              repair.setStatus(status);

              // actual_completion_date records when the REPAIR finished, so it is
              // stamped as soon as the shop says the work is done - at
              // READY_FOR_INVOICE, not at COMPLETED. Mirrors
              // tickets_completion_matches_status in V17.
              if (TicketStatus.COMPLETED.equals(status)
                  || TicketStatus.READY_FOR_INVOICE.equals(status)) {
                // Only stamp it once. Moving between the two finished states, or
                // invoicing a car days later, must not rewrite when it was fixed.
                if (repair.getActualCompletionDate() == null) {
                  repair.setActualCompletionDate(LocalDate.now());
                }
              } else {
                // Back to open work: the repair is not finished after all.
                repair.setActualCompletionDate(null);
              }

              repository.save(repair);
              if (!Objects.equals(oldStatus, status)) {
                activity.record(
                    repair, "STATUS", readable(oldStatus) + " → " + readable(status));
              }
              return true;
            })
        .orElse(false);
  }

  /**
   * A ticket with a no-invoice technician on it (V23, Alex) is never invoiced, so READY_FOR_INVOICE
   * becomes COMPLETED and the car goes straight to History. Every other status passes through.
   */
  private static String skipInvoiceIfNeeded(VehicleRepair repair, String status) {
    return TicketStatus.READY_FOR_INVOICE.equals(status) && repair.getSkipsInvoice()
        ? TicketStatus.COMPLETED
        : status;
  }

  /**
   * READY_FOR_INVOICE becomes COMPLETED once the invoice exists. Admin only, from the Invoices
   * page.
   *
   * <p>Deliberately not a parameter on updateRepairStatus: refusing every other source status means
   * a car still on the lift cannot be completed by accident.
   *
   * <p>Does not touch actual_completion_date. That records when the repair finished, which happened
   * at READY_FOR_INVOICE; stamping it again here would rewrite history every time an invoice was
   * written late.
   */
  @Transactional
  public boolean markInvoiced(Long id) {
    return repository
        .findById(id)
        .map(
            repair -> {
              if (!TicketStatus.READY_FOR_INVOICE.equals(repair.getStatus())) {
                throw new IllegalArgumentException(
                    "Only a ticket marked Ready for invoice can be invoiced. This one is "
                        + readable(repair.getStatus())
                        + ".");
              }
              repair.setStatus(TicketStatus.COMPLETED);
              repository.save(repair);
              // No amount: every signed-in account can read this feed.
              activity.record(repair, "INVOICED", "Invoice completed");
              return true;
            })
        .orElse(false);
  }

  @Transactional
  public boolean assignWorker(Long id, String workerNames) {
    return repository
        .findById(id)
        .map(
            repair -> {
              String before = repair.getAssignedWorker();
              assembly.applyTechnicians(repair, workerNames);
              repository.save(repair);
              String after = repair.getAssignedWorker();
              if (!Objects.equals(before, after)) {
                activity.record(
                    repair, "ASSIGNED", after == null || after.isBlank() ? "Unassigned" : after);
              }
              // Assigning a no-invoice technician to a car already waiting on an
              // invoice: that invoice will never be written, so finish it now.
              String oldStatus = repair.getStatus();
              String status = skipInvoiceIfNeeded(repair, oldStatus);
              if (!Objects.equals(oldStatus, status)) {
                repair.setStatus(status);
                repository.save(repair);
                activity.record(
                    repair, "STATUS", readable(oldStatus) + " → " + readable(status));
              }
              return true;
            })
        .orElse(false);
  }

  @Transactional
  public boolean updatePricing(Long id, VehicleRepair pricingData) {
    java.util.Optional<VehicleRepair> optionalRepair = repository.findById(id);

    if (optionalRepair.isPresent()) {
      VehicleRepair repair = optionalRepair.get();

      repair.setRetailPrice(pricingData.getRetailPrice());
      repair.setLaborPrice(pricingData.getLaborPrice());
      repair.setIncludeRetail(pricingData.getIncludeRetail());
      repair.setIncludeLabor(pricingData.getIncludeLabor());

      if (pricingData.getBillingType() != null) {
        repair.setBillingType(pricingData.getBillingType());
      }

      repository.save(repair);
      // No amount in the detail: shop-view users can read the feed.
      activity.record(repair, "PRICING", null);
      return true;
    }
    return false;
  }

  @Transactional
  public boolean updateServiceType(Long id, String newServiceType) {
    return repository
        .findById(id)
        .map(
            repair -> {
              String before = repair.getServiceType();
              assembly.applyServices(repair, newServiceType);
              repository.save(repair);
              String after = repair.getServiceType();
              if (!Objects.equals(before, after)) {
                activity.record(repair, "SERVICES", after);
              }
              return true;
            })
        .orElse(false);
  }

  @Transactional
  public boolean updateNotes(Long id, String notes) {
    return repository
        .findById(id)
        .map(
            repair -> {
              String before = repair.getNotes();
              // Blank and null both mean "no notes" - store one of them, not both.
              repair.setNotes(notes == null || notes.isBlank() ? null : notes);
              repository.save(repair);
              if (!Objects.equals(before, repair.getNotes())) {
                activity.record(repair, "NOTES", null);
              }
              return true;
            })
        .orElse(false);
  }

  @Transactional
  public boolean updateCustomerName(Long id, String fullName, String phone) {
    return repository
        .findById(id)
        .map(
            repair -> {
              String before = repair.getCustomerName();
              String phoneBefore = repair.getCustomerPhone();
              assembly.applyCustomer(repair, fullName, phone);
              repository.save(repair);
              String after = repair.getCustomerName();
              if (!Objects.equals(before, after)) {
                activity.record(repair, "CUSTOMER", before + " → " + after);
              } else if (!Objects.equals(phoneBefore, repair.getCustomerPhone())) {
                // No amount and no number in the detail: the feed is readable by
                // every signed-in account.
                activity.record(repair, "CUSTOMER", "Phone number recorded");
              }
              return true;
            })
        .orElse(false);
  }

  /** Moving the due date changes the ticket's priority, so the queue reorders after this. */
  @Transactional
  public boolean updateDueDate(Long id, LocalDate dueDate) {
    return repository
        .findById(id)
        .map(
            repair -> {
              LocalDate before = repair.getExpectedCompletionDate();
              repair.setExpectedCompletionDate(dueDate);
              repository.save(repair);
              if (!Objects.equals(before, dueDate)) {
                activity.record(repair, "DUE_DATE", before + " → " + dueDate);
              }
              return true;
            })
        .orElse(false);
  }

  @Transactional
  public boolean updateLineItems(Long id, List<TicketLineItem> incoming) {
    return repository
        .findById(id)
        .map(
            repair -> {
              // Mutate the tracked collection rather than replacing it, or
              // orphanRemoval throws at flush.
              repair.getLineItems().clear();
              for (int i = 0; i < incoming.size(); i++) {
                TicketLineItem item = incoming.get(i);
                item.setId(null); // always insert; never adopt a client-supplied id
                item.setTicket(repair);
                item.setPosition(i);
                repair.getLineItems().add(item);
              }
              repository.save(repair);
              activity.record(repair, "LINE_ITEMS", null);
              return true;
            })
        .orElse(false);
  }

  @Transactional
  public boolean updateSeverity(Long id, int severity) {
    return repository
        .findById(id)
        .map(
            repair -> {
              int before = repair.getSeverity();
              repair.setSeverity(severity);
              repository.save(repair);
              if (before != severity) {
                activity.record(repair, "SEVERITY", "Level " + before + " → Level " + severity);
              }
              return true;
            })
        .orElse(false);
  }

  /** Records the deletion before the row is gone, so the feed can still name the car. */
  @Transactional
  public boolean deleteRepair(Long id) {
    return repository
        .findById(id)
        .map(
            repair -> {
              Vehicle vehicle = repair.getVehicle();
              activity.record(repair, "DELETED", null);
              repository.delete(repair);

              // A car with no tickets left has no history worth keeping. Without
              // this, a vehicle created from a mistyped VIN stays on file and the
              // next ticket for that plate silently reuses it. The flush matters:
              // the FK is "on delete restrict", so the ticket must really be gone
              // before the count is taken and the vehicle removed.
              if (vehicle != null && vehicle.getId() != null) {
                repository.flush();
                if (repository.countByVehicleId(vehicle.getId()) == 0) {
                  vehicles.delete(vehicle);
                }
              }
              return true;
            })
        .orElse(false);
  }

  /**
   * Marks the ticket's vehicle as one the shop has seen before. Reached through a ticket so it
   * inherits the ADMIN rule on /api/repairs/**.
   */
  @Transactional
  public boolean updateComeback(Long ticketId, boolean isComeback) {
    return repository
        .findById(ticketId)
        .map(
            repair -> {
              Vehicle vehicle = repair.getVehicle();
              if (vehicle == null) {
                return false;
              }
              Boolean before = vehicle.getIsComeback();
              vehicle.setIsComeback(isComeback);
              vehicles.save(vehicle);
              if (!Objects.equals(before, isComeback)) {
                activity.record(
                    repair,
                    "COMEBACK",
                    isComeback ? "Marked as comeback" : "Cleared comeback status");
              }
              return true;
            })
        .orElse(false);
  }

  /**
   * The odometer reading, which the shop often does not have at drop-off.
   *
   * <p>Null leaves whatever is on file alone, so a blank field cannot wipe a reading already taken.
   * Stored on the vehicle, like updateComeback.
   */
  @Transactional
  public boolean updateMileage(Long ticketId, Integer mileage) {
    return repository
        .findById(ticketId)
        .map(
            repair -> {
              Vehicle vehicle = repair.getVehicle();
              if (vehicle == null) {
                return false;
              }
              if (mileage == null) {
                return true;
              }
              Integer before = vehicle.getMileage();
              vehicle.setMileage(mileage);
              vehicles.save(vehicle);
              if (!Objects.equals(before, mileage)) {
                activity.record(repair, "MILEAGE", String.format("%,d", mileage));
              }
              return true;
            })
        .orElse(false);
  }

  private static String readable(String status) {
    return status == null ? "-" : status.replace('_', ' ');
  }
}
