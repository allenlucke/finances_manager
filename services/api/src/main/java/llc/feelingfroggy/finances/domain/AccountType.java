package llc.feelingfroggy.finances.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.persistence.Converter;

/**
 * Replaces the legacy {@code isCredit} boolean. Whether a balance is a liability is derivable
 * from the type, so there is no second flag to keep in sync.
 */
public enum AccountType implements CodedEnum {

    CHECKING("checking"),
    SAVINGS("savings"),
    CREDIT_CARD("credit_card"),
    BROKERAGE("brokerage"),
    /** A 401(k), IRA or similar, wherever it is held. */
    RETIREMENT("retirement"),
    /** A house or a car: worth what the person last said it was. */
    PROPERTY("property"),
    LOAN("loan"),
    CASH("cash");

    private final String code;

    AccountType(String code) {
        this.code = code;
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
    public static AccountType fromCode(String value) {
        if (value == null) {
            return null;
        }
        for (AccountType candidate : values()) {
            if (candidate.code.equalsIgnoreCase(value) || candidate.name().equalsIgnoreCase(value)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("Unknown AccountType: " + value);
    }

    /** Whether what it holds is owed, so its balance is zero or below. */
    public boolean owed() {
        return this == LOAN || this == CREDIT_CARD;
    }

    @Converter(autoApply = true)
    public static class Conv extends CodedEnumConverter<AccountType> {
        public Conv() {
            super(AccountType.class);
        }
    }
}
