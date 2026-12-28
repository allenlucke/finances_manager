package llc.feelingfroggy.finances.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.persistence.Converter;

/**
 * The period a {@link Target} amount is expressed in.
 */
public enum Cadence implements CodedEnum {

    WEEKLY("weekly", 52),
    MONTHLY("monthly", 12),
    QUARTERLY("quarterly", 4),
    YEARLY("yearly", 1);

    private final String code;
    private final int timesAYear;

    Cadence(String code, int timesAYear) {
        this.code = code;
        this.timesAYear = timesAYear;
    }

    /** How many of these make a year. A year is 52 weeks, as it is in {@code v_spend_vs_target}. */
    public int timesAYear() {
        return timesAYear;
    }

    /**
     * Also the JSON representation. Without {@code @JsonValue}, Jackson would emit and expect the
     * Java constant name, so the REST API would speak a different spelling from Postgres, the
     * Python service and the TypeScript client — which is exactly what {@link CodedEnum} exists to
     * prevent, and which showed up as a 400 on every transaction the UI tried to create.
     */
    @Override
    @JsonValue
    public String code() {
        return code;
    }

    /**
     * Accepts the code, case-insensitively.
     *
     * <p>Lenient on the way in and canonical on the way out: responses always carry the lowercase
     * code, but a caller sending {@code DEBIT} is understood rather than rejected.
     */
    @JsonCreator
    public static Cadence fromCode(String value) {
        if (value == null) {
            return null;
        }
        for (Cadence candidate : values()) {
            if (candidate.code.equalsIgnoreCase(value) || candidate.name().equalsIgnoreCase(value)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("Unknown Cadence: " + value);
    }

    @Converter(autoApply = true)
    public static class Conv extends CodedEnumConverter<Cadence> {
        public Conv() {
            super(Cadence.class);
        }
    }
}
