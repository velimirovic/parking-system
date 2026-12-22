package com.sep.parking.extension;

import com.sep.parking.session.SessionDtos.DurationOption;
import com.sep.parking.session.SessionDtos.PaymentSummary;
import com.sep.parking.session.SessionDtos.RuleCheck;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ExtensionDtos {

    private ExtensionDtos() {
    }

    public record ExtensionQuoteRequest(
            @NotNull(message = "Izaberite trajanje.") @Min(value = 1, message = "Neispravno trajanje.")
            @Max(value = 1440, message = "Neispravno trajanje.") Integer durationMinutes) {
    }

    /**
     * @param expectedAmount iznos koji je korisnik video u obracunu produzenja (PRICE_CHANGED ako se razlikuje)
     * @param requestId      jedinstven ID zahteva; ponovljen zahtev (dvostruki klik) vraca isti nalog
     */
    public record ExtensionRequest(
            @NotNull(message = "Izaberite trajanje.") @Min(value = 1, message = "Neispravno trajanje.")
            @Max(value = 1440, message = "Neispravno trajanje.") Integer durationMinutes,
            @NotNull(message = "Nedostaje obračunati iznos.") @DecimalMin(value = "0.01") BigDecimal expectedAmount,
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9-]{8,64}$", message = "Neispravan ID zahteva.") String requestId) {
    }

    /**
     * Obracun produzenja. Kupuje se period od trenutnog kraja sesije ({@code currentEndsAt}) do {@code newEndsAt}.
     *
     * @param maxAvailableMinutes najvise minuta koje se trenutno moze dodati (pravila zone i radno vreme naplate)
     * @param payBy               do kada plaćanje mora biti odobreno da bi se produzenje primenilo (= kraj sesije)
     * @param warning             upozorenje kada je do isteka ostalo malo vremena (null inace)
     * @param pendingPayment      produzenje koje je vec u toku (null ako ga nema)
     */
    public record ExtensionQuote(UUID sessionId, int durationMinutes, Instant currentEndsAt, Instant newEndsAt,
                                 BigDecimal ratePerHour, BigDecimal amount, String currency, boolean valid,
                                 int maxAvailableMinutes, int extensionCount, Integer maxExtensions,
                                 Integer maxTotalMinutes, int totalMinutes, Instant payBy, String warning,
                                 List<RuleCheck> checks, List<DurationOption> durations,
                                 PaymentSummary pendingPayment) {
    }
}
