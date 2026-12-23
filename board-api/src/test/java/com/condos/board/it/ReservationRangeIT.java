package com.condos.board.it;

import com.condos.board.model.Reservation;
import com.condos.board.model.ReservationStatus;
import com.condos.board.repository.AmenityRepository;
import com.condos.board.repository.ReservationRepository;
import com.condos.board.service.ReservationService;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S11-07 (ARQ-72) con Mongo real: los filtros de reservas por rango incluyen el primer y el último día.
 * Antes, el derivado {@code …DateBetween…} era exclusivo: "Hoy" (from = to = hoy) no devolvía nada y
 * "Próximos 7 días" perdía hoy y el día 7.
 */
@Tag("it")
class ReservationRangeIT {

    static MongoDBContainer mongoC;
    static MongoClient client;

    static final LocalDate TODAY = LocalDate.of(2026, 12, 23);

    ReservationService service;
    ReservationRepository repo;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        mongoC = new MongoDBContainer("mongo:7");
        mongoC.start();
        client = MongoClients.create(mongoC.getConnectionString());
    }

    @AfterAll
    static void stop() {
        if (client != null) client.close();
        if (mongoC != null) mongoC.stop();
    }

    void reservation(String boardId, String amenityId, LocalDate date, ReservationStatus status) {
        repo.save(Reservation.builder().orgId("A").boardId(boardId).amenityId(amenityId).unitId("u-1")
                .requestedBy("res-1").date(date).startTime("10:00").endTime("11:00").status(status).build());
    }

    @BeforeEach
    void seed() {
        var mongo = new MongoTemplate(client, "condos_reservation_range_it");
        mongo.getDb().drop();
        var f = new MongoRepositoryFactory(mongo);
        repo = f.getRepository(ReservationRepository.class);
        service = new ReservationService(repo, f.getRepository(AmenityRepository.class));

        reservation("b1", "alberca", TODAY.minusDays(1), ReservationStatus.CONFIRMED);   // ayer: fuera
        reservation("b1", "alberca", TODAY, ReservationStatus.CONFIRMED);                // hoy
        reservation("b1", "asador", TODAY.plusDays(3), ReservationStatus.CONFIRMED);
        reservation("b1", "alberca", TODAY.plusDays(7), ReservationStatus.CONFIRMED);    // día 7 (inclusive)
        reservation("b1", "alberca", TODAY.plusDays(8), ReservationStatus.CONFIRMED);    // fuera
        reservation("b1", "alberca", TODAY, ReservationStatus.CANCELLED);                // cancelada: fuera
        reservation("b2", "otra", TODAY, ReservationStatus.CONFIRMED);                   // otro condominio
    }

    static List<LocalDate> dates(List<Reservation> rs) {
        return rs.stream().map(Reservation::getDate).sorted().toList();
    }

    @Test
    void todayFilterReturnsTodaysReservation() {
        assertThat(dates(service.listByBoard("b1", TODAY, TODAY))).containsExactly(TODAY);
        assertThat(dates(service.listByAmenity("alberca", TODAY, TODAY))).containsExactly(TODAY);
    }

    @Test
    void nextSevenDaysIncludesTodayAndDaySeven() {
        assertThat(dates(service.listByBoard("b1", TODAY, TODAY.plusDays(7))))
                .containsExactly(TODAY, TODAY.plusDays(3), TODAY.plusDays(7));
        assertThat(dates(service.listByAmenity("alberca", TODAY, TODAY.plusDays(7))))
                .containsExactly(TODAY, TODAY.plusDays(7));
    }

    @Test
    void monthIncludesFirstAndLastDay() {
        reservation("b1", "asador", LocalDate.of(2026, 12, 1), ReservationStatus.CONFIRMED);
        reservation("b1", "asador", LocalDate.of(2027, 1, 1), ReservationStatus.CONFIRMED);
        // TODAY + 8 = 31 dic (último día del mes): debe venir; 1 ene no; 30 nov (sembrado como 'ayer' = 22 dic) sí está en el mes
        assertThat(dates(service.listByBoard("b1", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31))))
                .containsExactly(LocalDate.of(2026, 12, 1), TODAY.minusDays(1), TODAY, TODAY.plusDays(3),
                        TODAY.plusDays(7), LocalDate.of(2026, 12, 31));
    }
}
