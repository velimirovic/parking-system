package com.sep.parking.extension;

import com.sep.parking.common.config.ParkingTime;
import com.sep.parking.extension.ExtensionDtos.ExtensionQuote;
import com.sep.parking.session.ParkingSession;
import com.sep.parking.session.SessionDtos.CheckState;
import com.sep.parking.session.SessionDtos.DurationOption;
import com.sep.parking.session.SessionDtos.PaymentSummary;
import com.sep.parking.session.SessionDtos.RuleCheck;
import com.sep.parking.session.SessionStatus;
import com.sep.parking.zone.ParkingZone;
import com.sep.parking.zone.ZonePricing;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Pravila produzenja aktivne sesije i obracun dodatnog iznosa. Isti kod koriste obracun za prikaz i kreiranje
 * naloga, pa korisnik placa tacno iznos koji je video.
 *
 * <p>Produzenje kupuje period koji pocinje na trenutnom kraju sesije (bez rupe i bez preklapanja), pa cena zavisi
 * samo od tog perioda i tarife zone, a ne od trenutka kada stigne potvrda placanja.
 */
@Component
public class ExtensionRules {

    private static final int[] STANDARD_DURATIONS = {15, 30, 45, 60, 90, 120, 180, 240};
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");
    /** Kada je do isteka ostalo manje od ovoga, korisnik dobija upozorenje o pravilu za kasnu potvrdu. */
    static final Duration LATE_WARNING = Duration.ofMinutes(10);

    private final ZonePricing pricing;

    public ExtensionRules(ZonePricing pricing) {
        this.pricing = pricing;
    }

    /** Da li se sesija u ovom trenutku uopste moze produziti (dugme uz obavestenje o isteku). */
    public static boolean mayExtend(ParkingSession session, Instant now) {
        ParkingZone zone = session.getZone();
        return session.getStatus() == SessionStatus.ACTIVE && session.getEndsAt().isAfter(now)
                && zone.isExtensionAllowed()
                && (zone.getMaxExtensions() == null || session.getExtensionCount() < zone.getMaxExtensions())
                && (zone.getMaxTotalMinutes() == null || session.getDurationMinutes()
                        + zone.getDurationStepMinutes() <= zone.getMaxTotalMinutes());
    }

    public ExtensionQuote evaluate(ParkingSession session, ParkingZone zone, int durationMinutes, Instant now,
                                   PaymentSummary pendingPayment) {
        Instant from = session.getEndsAt();
        int step = zone.getDurationStepMinutes();
        List<RuleCheck> checks = new ArrayList<>();

        boolean active = session.getStatus() == SessionStatus.ACTIVE && from.isAfter(now);
        checks.add(check("SESSION_ACTIVE", "Sesija je aktivna", active,
                "Produžiti se može samo aktivna sesija kojoj plaćeno vreme još nije isteklo."));

        checks.add(check("EXTENSION_ALLOWED", "Produženje je dozvoljeno u zoni", zone.isExtensionAllowed(),
                "Produženje nije dozvoljeno u zoni " + zone.getName() + "."));

        Integer maxExtensions = zone.getMaxExtensions();
        boolean countOk = maxExtensions == null || session.getExtensionCount() < maxExtensions;
        checks.add(check("MAX_EXTENSIONS", "Broj produženja u granicama zone", countOk,
                "Iskorišćen je najveći broj produženja u ovoj zoni (" + maxExtensions + ")."));

        checks.add(check("NO_PENDING_EXTENSION", "Nema drugog produženja u toku", pendingPayment == null,
                "Produženje ove sesije je već u toku. Završite to plaćanje ili sačekajte njegov ishod."));

        boolean durationOk = durationMinutes >= step && durationMinutes <= zone.getMaxDurationMinutes()
                && durationMinutes % step == 0;
        checks.add(check("DURATION_LIMITS", "Trajanje u granicama zone", durationOk,
                "Produženje mora biti između " + step + " i " + zone.getMaxDurationMinutes() + " min, u koracima od "
                        + step + " min."));

        Integer maxTotal = zone.getMaxTotalMinutes();
        int leftByTotal = maxTotal == null ? Integer.MAX_VALUE : Math.max(0, maxTotal - session.getDurationMinutes());
        boolean totalOk = durationMinutes <= leftByTotal;
        checks.add(check("MAX_TOTAL_DURATION", "Ukupno trajanje u granicama zone", totalOk,
                "Ukupno trajanje sa produženjima može biti najviše " + maxTotal + " min — možete dodati još "
                        + leftByTotal + " min."));

        ZonePricing.Price price = pricing.price(zone, from, durationMinutes, zone.getMaxDurationMinutes());
        boolean charged = price.fullyCharged(durationMinutes);
        String until = price.chargingEndsAt() == null ? ""
                : " u " + HHMM.format(price.chargingEndsAt().atZone(ParkingTime.ZONE));
        checks.add(check("CHARGING_HOURS", "U okviru radnog vremena naplate", charged,
                price.rateAtStart() == null
                        ? "Posle isteka sesije nema naplate u ovoj zoni — produženje nije potrebno."
                        : "Naplata se završava" + until + " — produženje ne sme trajati duže od toga."));

        boolean extendable = active && zone.isExtensionAllowed() && countOk && pendingPayment == null;
        int maxAvailable = 0;
        if (extendable) {
            int limit = Math.min(zone.getMaxDurationMinutes(), Math.min(leftByTotal, price.chargeableMinutes()));
            maxAvailable = (limit / step) * step;
        }

        List<DurationOption> durations = new ArrayList<>();
        for (int d : STANDARD_DURATIONS) {
            if (d >= step && d <= zone.getMaxDurationMinutes() && d % step == 0) {
                durations.add(new DurationOption(d, d <= maxAvailable));
            }
        }

        boolean valid = checks.stream().allMatch(c -> c.state() == CheckState.OK);
        String warning = null;
        if (valid && Duration.between(now, from).compareTo(LATE_WARNING) < 0) {
            warning = "Parking ističe u " + HHMM.format(from.atZone(ParkingTime.ZONE))
                    + ". Produženje se primenjuje samo ako plaćanje bude odobreno do tada; ako bude odobreno kasnije, "
                    + "iznos se vraća istim načinom plaćanja.";
        }

        return new ExtensionQuote(session.getId(), durationMinutes, from,
                from.plus(durationMinutes, ChronoUnit.MINUTES), price.rateAtStart(), charged ? price.amount() : null,
                zone.getCurrency(), valid, maxAvailable, session.getExtensionCount(), maxExtensions, maxTotal,
                session.getDurationMinutes(), from, warning, checks, durations, pendingPayment);
    }

    public static RuleCheck firstFailure(ExtensionQuote quote) {
        return quote.checks().stream().filter(c -> c.state() != CheckState.OK).findFirst().orElse(null);
    }

    private static RuleCheck check(String code, String label, boolean ok, String failMessage) {
        return new RuleCheck(code, label, ok ? CheckState.OK : CheckState.FAIL, ok ? null : failMessage);
    }
}
