package com.condos.billing.jobs;

import com.condos.billing.model.Charge;
import com.condos.billing.time.BusinessCalendar;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** S2-05: criterio del updateMulti (QA-S2-05n), $inc version y manejo de errores. */
@ExtendWith(OutputCaptureExtension.class)
class ChargeOverdueJobTest {

    static BusinessCalendar at(String instant) {
        return new BusinessCalendar(Clock.fixed(Instant.parse(instant), ZoneId.of("America/Mexico_City")));
    }

    @Test
    void updateCriteriaIsOpenStatusesAndDueBeforeLocalMidnight() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.updateMulti(any(Query.class), any(Update.class), eq(Charge.class)))
                .thenReturn(UpdateResult.acknowledged(3, 3L, null));
        var job = new ChargeOverdueJob(mongo, at("2027-02-11T06:15:00Z"));

        assertThat(job.run("test")).isEqualTo(3);

        var q = ArgumentCaptor.forClass(Query.class);
        var u = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateMulti(q.capture(), u.capture(), eq(Charge.class));
        Document query = q.getValue().getQueryObject();
        assertThat(((Document) query.get("status")).get("$in")).isEqualTo(List.of("PENDING", "PARTIALLY_PAID"));
        Object lt = ((Document) query.get("dueDate")).get("$lt");
        Instant ltInstant = lt instanceof Date d ? d.toInstant() : (Instant) lt;
        assertThat(ltInstant).isEqualTo(Instant.parse("2027-02-11T06:00:00Z")); // 00:00 del 11 en CDMX
        Document update = u.getValue().getUpdateObject();
        assertThat(((Document) update.get("$set")).get("status")).isEqualTo("OVERDUE");
        assertThat(((Document) update.get("$inc")).get("version")).isEqualTo(1);
    }

    @Test
    void errorsAreLoggedAndNeverPropagate(CapturedOutput out) {
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.updateMulti(any(Query.class), any(Update.class), eq(Charge.class)))
                .thenThrow(new IllegalStateException("mongo down"));
        var job = new ChargeOverdueJob(mongo, at("2027-02-11T06:15:00Z"));

        assertThat(job.run("scheduled")).isZero();
        assertThat(out.getAll()).contains("Unhandled exception").contains("cargos procesados: 0");
    }
}
