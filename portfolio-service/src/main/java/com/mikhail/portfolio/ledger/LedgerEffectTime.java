package com.mikhail.portfolio.ledger;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/** A proven role and precision for one component. The raw representation is never a database timestamp. */
public record LedgerEffectTime(Role role, Granularity granularity, String original, String clock, String basis,
                               boolean reportDayProved) {
    public static final ZoneId REPORT_ZONE = ZoneId.of("Europe/Moscow");
    public enum Role { EXECUTION, CASH_BOOKING, FEE_BOOKING }
    public enum Granularity {
        DATE_ONLY(0), SECOND(1_000_000_000), MILLISECOND(1_000_000), MICROSECOND(1_000), NANOSECOND(1);
        private final int nanos;
        Granularity(int nanos) { this.nanos = nanos; }
    }

    public LedgerEffectTime(Role role, Granularity granularity, String original, String clock, String basis) {
        this(role, granularity, original, clock, basis, true);
        if (granularity == Granularity.DATE_ONLY) throw new IllegalArgumentException("Specify which calendar the date proves");
    }

    public static LedgerEffectTime reportDate(Role role, String original, String basis) {
        return new LedgerEffectTime(role, Granularity.DATE_ONLY, original, null, basis, true);
    }

    public static LedgerEffectTime sourceDate(Role role, String original, String basis) {
        return new LedgerEffectTime(role, Granularity.DATE_ONLY, original, null, basis, false);
    }

    public LedgerEffectTime {
        if (role == null || granularity == null) throw new IllegalArgumentException("Time role and precision are required");
        ManualLedgerService.validatePositionText(original);
        ManualLedgerService.validatePositionText(basis);
        if (clock != null) ManualLedgerService.validatePositionText(clock);
        try {
            if (granularity == Granularity.DATE_ONLY) {
                if (clock != null) throw new IllegalArgumentException("Date-only evidence cannot prove an execution clock");
                ManualLedgerService.validateDate(LocalDate.parse(original), "Effect date is required");
            } else {
                if (!reportDayProved) throw new IllegalArgumentException("An offset instant establishes its report day");
                var parsed = OffsetDateTime.parse(original);
                if (parsed.getNano() % granularity.nanos != 0) {
                    throw new IllegalArgumentException("Raw time is not aligned with the evidenced precision");
                }
                ManualLedgerService.validateDate(parsed.atZoneSameInstant(REPORT_ZONE).toLocalDate(), "Effect date is required");
            }
        } catch (DateTimeException error) {
            throw new IllegalArgumentException("Time proof needs a calendar date or an offset timestamp", error);
        }
    }

    public LocalDate day() {
        return reportDayProved ? recordedDate() : null;
    }

    // Unknown report-day mapping retains the source calendar date, but does not book it on that day.
    LocalDate recordedDate() {
        return granularity == Granularity.DATE_ONLY ? LocalDate.parse(original)
                : OffsetDateTime.parse(original).atZoneSameInstant(REPORT_ZONE).toLocalDate();
    }

    boolean precedes(LedgerEffectTime other) {
        if (other == null || role != other.role || clock == null || !clock.equals(other.clock)) return false;
        return !instant().plusNanos(granularity.nanos).isAfter(other.instant());
    }

    private Instant instant() {
        return OffsetDateTime.parse(original).toInstant();
    }
}
