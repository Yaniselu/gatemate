package app.gatemate.trip;

import app.gatemate.airport.AirportCatalog;
import app.gatemate.alert.AlertService;
import app.gatemate.common.Messages;
import app.gatemate.config.GatemateProperties;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@Component
public class FlightStatusJob {
    private static final Logger log = LoggerFactory.getLogger(FlightStatusJob.class);
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mmX", Locale.ROOT);
    private final Repos.Flights flights;
    private final AlertService alerts;
    private final AirportCatalog airports;
    private final String key;
    private final RestClient http = app.gatemate.common.Http.builder().baseUrl("https://aerodatabox.p.rapidapi.com").build();

    private static final Duration RETRY = Duration.ofHours(12);
    private final java.util.Map<java.util.UUID, Instant> tried = new java.util.concurrent.ConcurrentHashMap<>();
    private final org.springframework.beans.factory.ObjectProvider<TripService> trips;

    public FlightStatusJob(Repos.Flights flights, AlertService alerts, AirportCatalog airports, GatemateProperties props,
            org.springframework.beans.factory.ObjectProvider<TripService> trips) {
        this.trips = trips;
        this.flights = flights;
        this.alerts = alerts;
        this.airports = airports;
        this.key = props.integrations().aeroDataBoxKey();
    }

    @Scheduled(fixedDelayString = "${gatemate.integrations.status-interval:PT10M}", initialDelay = 60_000)
    @Transactional
    public void refresh() {
        if (key == null || key.isBlank()) return;
        var now = Instant.now();
        for (var f : flights.findByDepartureAtBetween(now.minus(Duration.ofHours(2)), now.plus(Duration.ofHours(24)))) {
            try {
                update(f);
            } catch (Exception e) {
                log.debug("status {}: {}", f.flightNumber, e.getMessage());
            }
        }
    }

    private JsonNode lookup(FlightEntity f) {
        String number = f.flightNumber.replace(" ", "");
        LocalDate day = f.departureAt.atZone(zone(f.fromIata)).toLocalDate();
        JsonNode list = http.get().uri("/flights/number/{n}/{d}?withAircraftImage=false&withLocation=false&dateLocalRole=Departure", number, day)
                .header("X-RapidAPI-Key", key).header("X-RapidAPI-Host", "aerodatabox.p.rapidapi.com").retrieve().body(JsonNode.class);
        if (list == null || !list.isArray()) return null;
        for (JsonNode s : list) if (f.fromIata.equals(s.path("departure").path("airport").path("iata").asString(""))) return s;
        return null;
    }

    public void applySchedule(FlightEntity f) {
        if (key == null || key.isBlank()) return;
        try {
            JsonNode s = lookup(f);
            if (s != null) schedule(f, s);
        } catch (Exception e) {
            log.debug("schedule {}: {}", f.flightNumber, e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${gatemate.integrations.schedule-interval:PT1H}", initialDelay = 120_000)
    @Transactional
    public void resolveEstimated() {
        if (key == null || key.isBlank()) return;
        var now = Instant.now();
        tried.values().removeIf(t -> t.isBefore(now.minus(RETRY)));
        int calls = 0;
        for (var f : flights.findByTimeEstimatedTrueAndDepartureAtBetween(now.minus(Duration.ofHours(12)), now.plus(Duration.ofDays(330)))) {
            if (calls >= 25) break;
            if (tried.containsKey(f.id)) continue;
            tried.put(f.id, now);
            calls++;
            applySchedule(f);
            if (!f.timeEstimated) {
                flights.save(f);
                trips.ifAvailable(t -> t.refreshTrip(f.tripId));
            }
        }
    }

    public boolean schedule(FlightEntity f, JsonNode s) {
        Instant dep = parse(s.path("departure").path("scheduledTime").path("utc").asString(null));
        Instant arr = parse(s.path("arrival").path("scheduledTime").path("utc").asString(null));
        if (dep == null || (!f.timeEstimated && !f.arrivalEstimated)) return false;
        if (f.timeEstimated && Duration.between(f.departureAt, dep).abs().toHours() > 20) return false;
        Duration block = Duration.between(f.departureAt, f.arrivalAt);
        if (f.timeEstimated) {
            f.departureAt = dep;
            f.boardingAt = dep.minus(Duration.ofMinutes(40));
            f.timeEstimated = false;
        }
        if (f.arrivalEstimated && arr != null && arr.isAfter(f.departureAt)) {
            f.arrivalAt = arr;
            f.arrivalEstimated = false;
        } else {
            f.arrivalAt = f.departureAt.plus(block);
        }
        return true;
    }

    void update(FlightEntity f) {
        JsonNode s = lookup(f);
        if (s != null) {
            schedule(f, s);
            JsonNode dep = s.path("departure");
            String model = s.path("aircraft").path("model").asString("");
            if (!model.isBlank()) {
                f.aircraftType = model.length() > 40 ? model.substring(0, 40) : model;
                String reg = s.path("aircraft").path("reg").asString("");
                f.aircraftReg = reg.isBlank() ? f.aircraftReg : reg.length() > 12 ? reg.substring(0, 12) : reg;
            }
            String gate = dep.path("gate").asString(null);
            String terminal = dep.path("terminal").asString(null);
            String status = s.path("status").asString("");
            Instant revised = parse(dep.path("revisedTime").path("utc").asString(null));

            if (gate != null && !gate.equals(f.gate)) {
                boolean changed = f.gate != null;
                f.gate = gate;
                alerts.notifyTrip(f.tripId, f.id, "gate", l -> Messages.get(l, changed ? "gate.changed" : "gate.assigned", "gate", gate),
                        l -> Messages.get(l, terminal != null ? "gate.bodyTerminal" : "gate.body", "flight", f.flightNumber, "to", f.toIata, "gate", gate, "terminal", terminal));
            }
            if (terminal != null) f.terminal = terminal;
            if ("Canceled".equalsIgnoreCase(status) || "CanceledUncertain".equalsIgnoreCase(status)) {
                if (!"cancelled".equals(f.status)) {
                    f.status = "cancelled";
                    alerts.notifyTrip(f.tripId, f.id, "delay", l -> Messages.get(l, "cancelled.title", "flight", f.flightNumber), l -> Messages.get(l, "cancelled.body"));
                }
            } else if (revised != null) {
                Instant arrival = parse(s.path("arrival").path("revisedTime").path("utc").asString(null));
                if (arrival == null) arrival = parse(s.path("arrival").path("predictedTime").path("utc").asString(null));
                applyDelay(f, revised, arrival);
            } else if ("Boarding".equalsIgnoreCase(status) && !Objects.equals(f.status, "boarding")) {
                f.status = "boarding";
                String atGate = f.gate;
                alerts.notifyTrip(f.tripId, f.id, "boarding", l -> Messages.get(l, "boarding.title", "flight", f.flightNumber),
                        l -> atGate != null ? Messages.get(l, "boarding.bodyGate", "gate", atGate) : Messages.get(l, "boarding.body"));
            } else if ("Departed".equalsIgnoreCase(status)) {
                f.status = "departed";
            }
            flights.save(f);
        }
    }

    public void applyDelay(FlightEntity f, Instant departure, Instant arrival) {
        int late = (int) Math.max(0, Duration.between(f.departureAt, departure).toMinutes());
        if (late < 5) late = 0;
        int lateIn = arrival != null ? (int) Math.max(0, Duration.between(f.arrivalAt, arrival).toMinutes()) : late;
        int before = f.delayMinutes;
        f.delayMinutes = late;
        f.arrivalDelayMinutes = lateIn;
        if (late >= 15) {
            boolean news = !"delayed".equals(f.status) || Math.abs(late - before) >= 10;
            f.status = "delayed";
            if (news) {
                String dep = local(f.departs(), f.fromIata), arr = local(f.arrives(), f.toIata), board = local(f.boards(), f.fromIata);
                int min = late;
                alerts.notifyTrip(f.tripId, f.id, "delay", l -> Messages.get(l, "delayed.title", "flight", f.flightNumber, "min", min),
                        l -> Messages.get(l, "delayed.body", "dep", dep, "arr", arr, "board", board));
            }
        } else if ("delayed".equals(f.status)) {
            f.status = "scheduled";
            String dep = local(f.departs(), f.fromIata);
            alerts.notifyTrip(f.tripId, f.id, "delay", l -> Messages.get(l, "ontime.title", "flight", f.flightNumber), l -> Messages.get(l, "ontime.body", "dep", dep));
        }
    }

    private ZoneId zone(String iata) {
        return airports.get(iata).map(a -> {
            try {
                return (ZoneId) ZoneId.of(a.tz());
            } catch (Exception e) {
                return (ZoneId) ZoneOffset.UTC;
            }
        }).orElse(ZoneOffset.UTC);
    }

    private String local(Instant t, String iata) {
        return t.atZone(zone(iata)).toLocalTime().withSecond(0).withNano(0).toString();
    }

    private static Instant parse(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return java.time.OffsetDateTime.parse(s.replace(' ', 'T').replace("Z", "+00:00")).toInstant();
        } catch (Exception e) {
            try {
                return java.time.OffsetDateTime.parse(s, LOCAL).toInstant();
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
