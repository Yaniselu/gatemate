package app.gatemate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.gatemate.common.ApiException;
import app.gatemate.trip.Repos;
import app.gatemate.trip.TripDtos;
import app.gatemate.trip.TripService;
import app.gatemate.user.UserEntity;
import app.gatemate.user.UserRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class FlightTimesTest {
    @Autowired TripService trips;
    @Autowired UserRepository users;
    @Autowired Repos.Flights flights;

    private UUID user() {
        var u = new UserEntity();
        u.email = "times+" + UUID.randomUUID() + "@example.com";
        u.displayName = "Ana Popescu";
        u.provider = "password";
        u.avatarColor = "#123456";
        u.lang = "en";
        u.proUntil = Instant.now().plusSeconds(86400);
        u.importToken = UUID.randomUUID().toString().replace("-", "");
        return users.save(u).id;
    }

    @Test
    void estimatedBoardingPassTimeCanBeCorrectedInLocalTime() {
        var me = user();
        LocalDate day = LocalDate.now().plusDays(3);
        var trip = trips.addManualFlight(me, new TripDtos.NewFlight("LO", "LOT", "6501", day + "T12:00:00", "OTP", "WAW", null, null, null, null));
        var id = UUID.fromString(trip.flights().get(0).id());
        var f = flights.findById(id).orElseThrow();
        f.timeEstimated = true;
        flights.save(f);
        assertThat(trips.flightDto(f, me).timeEstimated()).isTrue();

        var dto = trips.setTimes(me, id, new TripDtos.FlightTimes(day + "T12:45", null));

        var bucharest = ZoneId.of("Europe/Bucharest");
        assertThat(Instant.parse(dto.departure()).atZone(bucharest).toLocalTime().toString()).isEqualTo("12:45");
        assertThat(Instant.parse(dto.boardingTime()).atZone(bucharest).toLocalTime().toString()).isEqualTo("12:05");
        assertThat(dto.timeEstimated()).isFalse();
        assertThat(dto.arrivalEstimated()).isTrue();
        assertThat(dto.durationMinutes()).isEqualTo(trip.flights().get(0).durationMinutes());

        var withArrival = trips.setTimes(me, id, new TripDtos.FlightTimes(day + "T12:45", day + "T13:50"));
        assertThat(Instant.parse(withArrival.arrival()).atZone(ZoneId.of("Europe/Warsaw")).toLocalTime().toString()).isEqualTo("13:50");
        assertThat(withArrival.arrivalEstimated()).isFalse();
        assertThat(withArrival.durationMinutes()).isEqualTo(125);
    }

    @Test
    void onlyTheOwnerCanChangeTimesAndArrivalMustFollowDeparture() {
        var me = user();
        LocalDate day = LocalDate.now().plusDays(4);
        var trip = trips.addManualFlight(me, new TripDtos.NewFlight("W6", "Wizz Air", "3101", day + "T09:00:00", "OTP", "BCN", null, null, null, null));
        var id = UUID.fromString(trip.flights().get(0).id());
        assertThatThrownBy(() -> trips.setTimes(me, id, new TripDtos.FlightTimes(day + "T10:00", day + "T08:30"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> trips.setTimes(me, id, new TripDtos.FlightTimes(day.plusDays(5) + "T10:00", null))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> trips.setTimes(user(), id, new TripDtos.FlightTimes(day + "T10:00", null))).isInstanceOf(ApiException.class);
    }
}
