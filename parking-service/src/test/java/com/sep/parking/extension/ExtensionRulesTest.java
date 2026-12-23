package com.sep.parking.extension;

import static org.assertj.core.api.Assertions.assertThat;

import com.sep.parking.common.config.ParkingTime;
import com.sep.parking.extension.ExtensionDtos.ExtensionQuote;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.SessionDtos.CheckState;
import com.sep.parking.session.SessionDtos.PaymentSummary;
import com.sep.parking.session.SessionStatus;
import com.sep.parking.zone.ParkingZone;
import com.sep.parking.zone.ZonePricing;
import com.sep.parking.zone.ZoneTariff;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ExtensionRulesTest {

    private final ExtensionRules rules = new ExtensionRules(new ZonePricing());

    /** ponedeljak 16.11.2026. - sesija traje do 11:00 */
    private static final Instant END = local("2026-11-16T11:00");

    private ParkingZone zone;
    private ParkingSession session;

    @BeforeEach
    void setUp() {
        // Zona 1: pon-pet 07-21, 120 RSD/h, najvise 2 produzenja, ukupno 180 min
        zone = new ParkingZone();
        zone.setId(1L);
        zone.setName("Zona 1");
        zone.setCurrency("RSD");
        zone.setMinDurationMinutes(15);
        zone.setMaxDurationMinutes(120);
        zone.setDurationStepMinutes(15);
        zone.setExtensionAllowed(true);
        zone.setMaxExtensions(2);
        zone.setMaxTotalMinutes(180);
        ZoneTariff t = new ZoneTariff();
        t.setZone(zone);
        t.setLabel("Pon – pet");
        t.setDayFrom((short) 1);
        t.setDayTo((short) 5);
        t.setStartMinute(420);
        t.setEndMinute(1260);
        t.setPricePerHour(new BigDecimal("120.00"));
        zone.getTariffs().add(t);

        session = new ParkingSession();
        session.setId(UUID.randomUUID());
        session.setZone(zone);
        session.setStatus(SessionStatus.ACTIVE);
        session.setDurationMinutes(60);
        session.setEndsAt(END);
    }

    private static Instant local(String dateTime) {
        return LocalDateTime.parse(dateTime).atZone(ParkingTime.ZONE).toInstant();
    }

    @Test
    void priceIsForPeriodAfterCurrentEnd() {
        ExtensionQuote q = rules.evaluate(session, zone, 30, END.minusSeconds(1800), null);

        assertThat(q.valid()).isTrue();
        assertThat(q.amount()).isEqualByComparingTo("60.00");
        assertThat(q.currentEndsAt()).isEqualTo(END);
        assertThat(q.newEndsAt()).isEqualTo(END.plusSeconds(1800));
        // 180 ukupno - 60 vec placeno = 120
        assertThat(q.maxAvailableMinutes()).isEqualTo(120);
        assertThat(q.warning()).isNull();
    }

    @Test
    void secondExtensionIsRefusedWhileFirstIsInProgress() {
        PaymentSummary pending = new PaymentSummary(UUID.randomUUID(), "PRK-1", null, null, null, null, 30, null,
                null, null, null, null, null, null, null, null);
        ExtensionQuote q = rules.evaluate(session, zone, 30, END.minusSeconds(1800), pending);

        assertThat(q.valid()).isFalse();
        assertThat(ExtensionRules.firstFailure(q).code()).isEqualTo("NO_PENDING_EXTENSION");
        assertThat(q.maxAvailableMinutes()).isZero();
    }

    @Test
    void zoneLimitsAreEnforced() {
        session.setExtensionCount(2);
        assertThat(ExtensionRules.firstFailure(rules.evaluate(session, zone, 15, END.minusSeconds(600), null)).code())
                .isEqualTo("MAX_EXTENSIONS");

        session.setExtensionCount(0);
        session.setDurationMinutes(165);
        ExtensionQuote q = rules.evaluate(session, zone, 30, END.minusSeconds(600), null);
        assertThat(ExtensionRules.firstFailure(q).code()).isEqualTo("MAX_TOTAL_DURATION");
        assertThat(q.maxAvailableMinutes()).isEqualTo(15);

        zone.setExtensionAllowed(false);
        assertThat(ExtensionRules.firstFailure(rules.evaluate(session, zone, 15, END.minusSeconds(600), null)).code())
                .isEqualTo("EXTENSION_ALLOWED");
    }

    @Test
    void expiredSessionCannotBeExtended() {
        ExtensionQuote q = rules.evaluate(session, zone, 30, END.plusSeconds(1), null);
        assertThat(q.valid()).isFalse();
        assertThat(q.checks().get(0).state()).isEqualTo(CheckState.FAIL);
    }

    @Test
    void extensionCannotRunPastChargingHours() {
        session.setEndsAt(local("2026-11-16T20:30"));
        ExtensionQuote q = rules.evaluate(session, zone, 60, local("2026-11-16T20:00"), null);
        assertThat(ExtensionRules.firstFailure(q).code()).isEqualTo("CHARGING_HOURS");
        assertThat(q.maxAvailableMinutes()).isEqualTo(30);
    }

    @Test
    void shortlyBeforeExpiryUserIsWarnedAboutTheRule() {
        ExtensionQuote q = rules.evaluate(session, zone, 30, END.minusSeconds(240), null);
        assertThat(q.valid()).isTrue();
        assertThat(q.warning()).contains("11:00").contains("vraća");
        assertThat(q.payBy()).isEqualTo(END);
    }
}
