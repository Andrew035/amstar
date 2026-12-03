package com.amstar.repair;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.amstar.repair.support.IntegrationTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A ticket from intake to deletion, through the API the shop actually uses.
 *
 * <p>Every mutation also writes a row to the activity feed, and that table has a CHECK constraint
 * listing the allowed actions. Adding a feature without adding its action to the constraint breaks
 * the feature in production; these tests exercise every action, so that mistake fails the build.
 */
public class TicketLifecycleTest extends IntegrationTest {

  @Test
  void everyChangeToATicketSticksAndIsRecorded() {
    String admin = adminToken();
    long id = createTicket(admin, "Kane", 3, "2026-12-01");

    assertOk(patch("/api/repairs/" + id + "/status", admin, Map.of("status", "IN_PROGRESS")));
    assertOk(patch("/api/repairs/" + id + "/severity", admin, Map.of("severity", 5)));
    assertOk(patch("/api/repairs/" + id + "/assign", admin, Map.of("worker", "Max, Melvin")));
    assertOk(
        patch(
            "/api/repairs/" + id + "/service", admin, Map.of("serviceType", "CLUTCH REPLACEMENT")));
    assertOk(patch("/api/repairs/" + id + "/due-date", admin, Map.of("dueDate", "2026-12-24")));
    assertOk(patch("/api/repairs/" + id + "/customer", admin, Map.of("customerName", "Kane Ruiz")));
    assertOk(
        patch("/api/repairs/" + id + "/notes", admin, Map.of("notes", "Waiting on the owner")));
    assertOk(
        patch(
            "/api/repairs/" + id + "/line-items",
            admin,
            Map.of(
                "items",
                List.of(
                    Map.of(
                        "description",
                        "FRONT ROTORS",
                        "unitPrice",
                        254.06,
                        "quantity",
                        1,
                        "vendor",
                        "PA")))));
    assertOk(
        patch(
            "/api/repairs/" + id + "/pricing",
            admin,
            Map.of("retailPrice", 1200.50, "includeRetail", true)));
    assertOk(patch("/api/repairs/" + id + "/comeback", admin, Map.of("isComeback", true)));

    Map<String, Object> ticket = ticketById(admin, id);
    assertEquals("IN_PROGRESS", ticket.get("status"));
    assertEquals(5, ticket.get("severity"));
    assertEquals("Kane Ruiz", ticket.get("customerName"));
    assertEquals("2026-12-24", ticket.get("expectedCompletionDate"));
    assertEquals("CLUTCH REPLACEMENT", ticket.get("serviceType"));
    assertEquals("Waiting on the owner", ticket.get("notes"));
    assertTrue(
        String.valueOf(ticket.get("assignedWorker")).contains("Max"), "technicians were not saved");

    // The feed must have logged each of these, which only works if every action
    // is listed in the activity_action_valid constraint. PARTS is deliberately
    // absent: the pad is gone, so nothing can produce it any more. The value
    // stays in the constraint for the rows that already carry it.
    List<String> actions = activityActions(admin);
    assertTrue(
        actions.containsAll(
            List.of(
                "CREATED",
                "STATUS",
                "SEVERITY",
                "ASSIGNED",
                "SERVICES",
                "DUE_DATE",
                "CUSTOMER",
                "NOTES",
                "LINE_ITEMS",
                "PRICING")),
        "the activity feed is missing actions, saw: " + actions);
  }

  @Test
  void completingATicketStampsTheDateAndReopeningClearsIt() {
    String admin = adminToken();
    long id = createTicket(admin, "Ruiz", 2, "2026-12-01");

    assertOk(patch("/api/repairs/" + id + "/status", admin, Map.of("status", "COMPLETED")));
    assertTrue(
        ticketById(admin, id).get("actualCompletionDate") != null,
        "a completed ticket must carry its completion date");

    assertOk(patch("/api/repairs/" + id + "/status", admin, Map.of("status", "PENDING")));
    assertEquals(
        null,
        ticketById(admin, id).get("actualCompletionDate"),
        "reopening a ticket must clear the completion date");

    // actual_completion_date records when the REPAIR finished, so it is stamped
    // at READY_FOR_INVOICE and has to survive being invoiced afterwards.
    assertOk(patch("/api/repairs/" + id + "/status", admin, Map.of("status", "READY_FOR_INVOICE")));
    Map<String, Object> ready = ticketById(admin, id);
    assertEquals("READY_FOR_INVOICE", ready.get("status"));
    Object repairFinished = ready.get("actualCompletionDate");
    assertTrue(repairFinished != null, "the repair is done, so the date is stamped here");

    assertOk(patch("/api/repairs/" + id + "/status", admin, Map.of("status", "COMPLETED")));
    assertEquals(
        repairFinished,
        ticketById(admin, id).get("actualCompletionDate"),
        "invoicing must not rewrite when the repair finished");

    // Back to open work: the repair turns out not to be finished after all.
    assertOk(patch("/api/repairs/" + id + "/status", admin, Map.of("status", "IN_PROGRESS")));
    assertEquals(null, ticketById(admin, id).get("actualCompletionDate"));
  }

  @Test
  void aNoInvoiceTechniciansTicketSkipsTheInvoice() {
    String admin = adminToken();

    // Marked ready for invoice with Alex on it: it finishes as COMPLETED instead.
    long direct = createTicket(admin, "Cousin", 2, "2026-12-01");
    assertOk(patch("/api/repairs/" + direct + "/assign", admin, Map.of("worker", "Alex")));
    assertEquals(true, ticketById(admin, direct).get("skipsInvoice"));
    assertOk(
        patch("/api/repairs/" + direct + "/status", admin, Map.of("status", "READY_FOR_INVOICE")));
    Map<String, Object> done = ticketById(admin, direct);
    assertEquals("COMPLETED", done.get("status"));
    assertTrue(done.get("actualCompletionDate") != null, "finished, so the date is stamped");

    // Already waiting on an invoice when Alex is added: that invoice is never written.
    long waiting = createTicket(admin, "Neighbor", 2, "2026-12-01");
    assertOk(patch("/api/repairs/" + waiting + "/assign", admin, Map.of("worker", "Max")));
    assertEquals(false, ticketById(admin, waiting).get("skipsInvoice"));
    assertOk(
        patch("/api/repairs/" + waiting + "/status", admin, Map.of("status", "READY_FOR_INVOICE")));
    assertEquals("READY_FOR_INVOICE", ticketById(admin, waiting).get("status"));
    assertOk(patch("/api/repairs/" + waiting + "/assign", admin, Map.of("worker", "Max, Alex")));
    assertEquals("COMPLETED", ticketById(admin, waiting).get("status"));
  }

  @Test
  void movingTheDueDateReordersTheQueue() {
    String admin = adminToken();
    // Dates relative to today: the urgency part of the score only starts counting
    // inside ten days of the due date, so fixed dates would stop testing anything.
    java.time.LocalDate today = java.time.LocalDate.now();
    long far = createTicket(admin, "Later", 3, today.plusDays(30).toString());
    long near = createTicket(admin, "Sooner", 3, today.plusDays(2).toString());

    assertEquals(near, firstInQueue(admin), "the nearer due date should rank higher");

    assertOk(
        patch(
            "/api/repairs/" + far + "/due-date",
            admin,
            Map.of("dueDate", today.minusDays(3).toString())));
    assertEquals(far, firstInQueue(admin), "an overdue ticket must move to the top");
  }

  @Test
  void anOverdueTicketOutranksOneDueLater() {
    String admin = adminToken();
    java.time.LocalDate today = java.time.LocalDate.now();
    long overdue = createTicket(admin, "Late", 2, today.minusDays(5).toString());
    createTicket(admin, "Comfortable", 5, today.plusDays(45).toString());

    assertEquals(
        overdue,
        firstInQueue(admin),
        "a late level-2 job should outrank a level-5 job that is not due for weeks");
  }

  @Test
  void deletingATicketLeavesItsHistoryReadable() {
    String admin = adminToken();
    long id = createTicket(admin, "Gone", 3, "2026-12-01");

    ApiResponse deleted = delete("/api/repairs/" + id, admin);
    assertEquals(204, deleted.status());

    assertTrue(activityActions(admin).contains("DELETED"), "the deletion was not recorded");
    assertTrue(
        queue(admin).stream().noneMatch(row -> ((Number) row.get("id")).longValue() == id),
        "the deleted ticket is still in the queue");
  }

  @Test
  void theSameCarComingBackDoesNotCreateASecondVehicle() {
    String admin = adminToken();
    Map<String, Object> vehicle =
        Map.of("licensePlate", "SAME123", "state", "NY", "make", "FORD", "model", "E-250");

    for (int visit = 0; visit < 2; visit++) {
      post(
          "/api/repairs",
          admin,
          Map.of(
              "customerName", "Repeat Customer",
              "vehicle", vehicle,
              "serviceType", "OIL CHANGE",
              "severity", 2,
              "expectedCompletionDate", "2026-12-01",
              "status", "PENDING"));
    }

    Integer vehicles =
        jdbc.queryForObject(
            "select count(*) from vehicles where upper(license_plate) = 'SAME123'", Integer.class);
    assertEquals(1, vehicles, "the same plate must reuse one vehicle record");
  }

  @Test
  void aServiceTypedForTheFirstTimeJoinsTheCatalog() {
    String admin = adminToken();
    long id = createTicket(admin, "New Work", 4, "2026-12-01");

    assertOk(
        patch("/api/repairs/" + id + "/service", admin, Map.of("serviceType", "flywheel swap")));

    Integer inCatalog =
        jdbc.queryForObject(
            "select count(*) from services where name = 'FLYWHEEL SWAP'", Integer.class);
    assertEquals(1, inCatalog, "a new service must be stored, uppercased, in the catalog");
  }

  @Test
  void anUnknownTechnicianNameIsIgnoredRatherThanInvented() {
    String admin = adminToken();
    long id = createTicket(admin, "Kane", 3, "2026-12-01");

    assertOk(patch("/api/repairs/" + id + "/assign", admin, Map.of("worker", "Max, Ghost Worker")));

    String assigned = String.valueOf(ticketById(admin, id).get("assignedWorker"));
    assertTrue(assigned.contains("Max"), "the real technician should still be assigned");
    assertFalse(assigned.contains("Ghost"), "an unknown name must not be invented on the roster");
  }

  @Test
  void aCorrectedVinReplacesTheMistypedOne() {
    String admin = adminToken();
    Map<String, Object> wrong =
        Map.of(
            "licensePlate",
            "FIX123",
            "state",
            "MD",
            "vin",
            "1AAAAAAAAAAAAAAAA",
            "make",
            "FORD",
            "model",
            "E-250");
    post(
        "/api/repairs",
        admin,
        Map.of(
            "customerName",
            "Typo",
            "vehicle",
            wrong,
            "serviceType",
            "OIL CHANGE",
            "severity",
            2,
            "expectedCompletionDate",
            "2026-12-01",
            "status",
            "PENDING"));

    Map<String, Object> right =
        Map.of(
            "licensePlate",
            "FIX123",
            "state",
            "MD",
            "vin",
            "2BBBBBBBBBBBBBBBB",
            "make",
            "HONDA",
            "model",
            "CIVIC");
    post(
        "/api/repairs",
        admin,
        Map.of(
            "customerName",
            "Typo",
            "vehicle",
            right,
            "serviceType",
            "OIL CHANGE",
            "severity",
            2,
            "expectedCompletionDate",
            "2026-12-01",
            "status",
            "PENDING"));

    String storedVin =
        jdbc.queryForObject(
            "select vin from vehicles where upper(license_plate) = 'FIX123'", String.class);
    assertEquals("2BBBBBBBBBBBBBBBB", storedVin, "the corrected VIN should win");
  }

  @Test
  void deletingTheLastTicketForACarRemovesTheCar() {
    String admin = adminToken();
    long id = createTicket(admin, "Mistake", 3, "2026-12-01");
    String plate =
        jdbc.queryForObject(
            "select v.license_plate from vehicles v"
                + " join service_tickets t on t.vehicle_id = v.id where t.id = ?",
            String.class,
            id);

    assertEquals(204, delete("/api/repairs/" + id, admin).status());

    Integer left =
        jdbc.queryForObject(
            "select count(*) from vehicles where license_plate = ?", Integer.class, plate);
    assertEquals(0, left, "a car with no tickets left should not stay on file");
  }

  @Test
  void deletingOneOfTwoTicketsKeepsTheCar() {
    String admin = adminToken();
    Map<String, Object> vehicle =
        Map.of("licensePlate", "KEEP99", "state", "NY", "make", "FORD", "model", "E-250");
    long first = ticketFor(admin, vehicle);
    ticketFor(admin, vehicle);

    assertEquals(204, delete("/api/repairs/" + first, admin).status());

    Integer left =
        jdbc.queryForObject(
            "select count(*) from vehicles where upper(license_plate) = 'KEEP99'", Integer.class);
    assertEquals(1, left, "a car with a ticket still open must not be deleted");
  }

  // --- helpers ------------------------------------------------------------

  /** Creates a ticket against a specific vehicle payload and returns its id. */
  /** Both fields are optional, and mileage is the latest reading, not the first. */
  @Test
  void aPhoneNumberAndMileageRoundTripAndAreOptional() {
    String admin = adminToken();

    ApiResponse created =
        post(
            "/api/repairs",
            admin,
            Map.of(
                "customerName", "Rosalind Okafor",
                "customerPhone", "(301) 555-0142",
                "serviceType", "OIL CHANGE",
                "severity", 2,
                "expectedCompletionDate", "2026-12-01",
                "vehicle",
                    Map.of(
                        "licensePlate", "MIL1001",
                        "state", "MD",
                        "make", "FORD",
                        "model", "F-150",
                        "year", 2016,
                        "mileage", 128450)));
    assertOk(created);
    long id = ((Number) created.asMap().get("id")).longValue();

    Map<String, Object> ticket = ticketById(admin, id);
    assertEquals("(301) 555-0142", ticket.get("customerPhone"));
    assertEquals(128450, ((Map<?, ?>) ticket.get("vehicle")).get("mileage"));

    // Neither is required: a ticket without them is accepted and reads back null.
    long bare = createTicket(admin, "Tobias Lindqvist", 3, "2026-12-02");
    assertEquals(null, ticketById(admin, bare).get("customerPhone"));
    assertEquals(null, ((Map<?, ?>) ticketById(admin, bare).get("vehicle")).get("mileage"));

    // The same car back in later: the odometer has moved on, and the newer
    // reading wins rather than the blank-filling rule the other fields use.
    assertOk(
        post(
            "/api/repairs",
            admin,
            Map.of(
                "customerName", "Rosalind Okafor",
                "serviceType", "TIRE ROTATION",
                "severity", 1,
                "expectedCompletionDate", "2026-12-20",
                "vehicle", Map.of("licensePlate", "MIL1001", "state", "MD", "mileage", 131900))));
    assertEquals(131900, ((Map<?, ?>) ticketById(admin, id).get("vehicle")).get("mileage"));

    // A blank number must not wipe one already on file.
    assertOk(
        patch(
            "/api/repairs/" + id + "/customer", admin, Map.of("customerName", "Rosalind Okafor")));
    assertEquals("(301) 555-0142", ticketById(admin, id).get("customerPhone"));
  }

  /** The shop often does not have either number at drop-off. */
  @Test
  void aPhoneNumberAndMileageCanBeFilledInLater() {
    String admin = adminToken();
    long id = createTicket(admin, "Ingrid Solheim", 3, "2026-12-05");

    assertEquals(null, ticketById(admin, id).get("customerPhone"));
    assertEquals(null, ((Map<?, ?>) ticketById(admin, id).get("vehicle")).get("mileage"));

    assertOk(
        patch(
            "/api/repairs/" + id + "/customer",
            admin,
            Map.of("customerName", "Ingrid Solheim", "customerPhone", "(443)-555-0199")));
    assertOk(patch("/api/repairs/" + id + "/mileage", admin, Map.of("mileage", 84210)));

    Map<String, Object> after = ticketById(admin, id);
    assertEquals("(443)-555-0199", after.get("customerPhone"));
    assertEquals(84210, ((Map<?, ?>) after.get("vehicle")).get("mileage"));

    // Correcting a reading, and proving MILEAGE reached activity_action_valid in
    // V19 - without it this write would come back a 409.
    assertOk(patch("/api/repairs/" + id + "/mileage", admin, Map.of("mileage", 84500)));
    assertEquals(84500, ((Map<?, ?>) ticketById(admin, id).get("vehicle")).get("mileage"));
    assertTrue(activityActions(admin).contains("MILEAGE"));

    // Out of range is a readable 400, not a constraint violation turned into 409.
    assertEquals(
        400,
        patch("/api/repairs/" + id + "/mileage", admin, Map.of("mileage", 9_000_000)).status());
    assertEquals(
        400, patch("/api/repairs/" + id + "/mileage", admin, Map.of("mileage", -5)).status());

    // A blank leaves the reading alone rather than wiping it.
    assertOk(patch("/api/repairs/" + id + "/mileage", admin, Map.of("mileage", "")));
    assertEquals(84500, ((Map<?, ?>) ticketById(admin, id).get("vehicle")).get("mileage"));
  }

  private long ticketFor(String token, Map<String, Object> vehicle) {
    ApiResponse created =
        post(
            "/api/repairs",
            token,
            Map.of(
                "customerName", "Repeat Customer",
                "vehicle", vehicle,
                "serviceType", "OIL CHANGE",
                "severity", 2,
                "expectedCompletionDate", "2026-12-01",
                "status", "PENDING"));
    assertOk(created);
    return ((Number) created.asMap().get("id")).longValue();
  }

  private void assertOk(ApiResponse response) {
    assertTrue(
        response.isOk(),
        "expected the change to be accepted, got " + response.status() + " " + response.body());
  }

  private List<Map<String, Object>> queue(String token) {
    return get("/api/repairs/queue", token).asList();
  }

  private long firstInQueue(String token) {
    return ((Number) queue(token).get(0).get("id")).longValue();
  }
}
