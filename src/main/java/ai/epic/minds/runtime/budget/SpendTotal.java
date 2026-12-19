package ai.epic.minds.runtime.budget;

import java.util.Objects;
import java.util.UUID;

/**
 * Money spent and requests made by one scope in one period: a stored total, or an amount to add to one.
 *
 * <p>{@link SpendLedger} produces these as settled increments and {@link SpendStore} keeps their
 * running sums, one row for each scope and period. Amounts are billionths of a US dollar
 * (nano-USD), the unit {@code ModelPricing} prices tokens in. A period is named by the UTC epoch
 * day it starts on: the day itself, or the first day of its calendar month.
 *
 * @param scope whose spend this is
 * @param scopeId the player or Core actor UUID, or {@link #SERVER_ID} for the whole server
 * @param period the kind of period
 * @param periodStartEpochDay UTC epoch day the period starts on
 * @param nanoUsd amount in nano-USD, at least 0
 * @param requests provider requests counted, at least 0
 */
public record SpendTotal(Scope scope, UUID scopeId, Period period, long periodStartEpochDay, long nanoUsd, long requests) {
    /** The scope id of the one whole-server total. */
    public static final UUID SERVER_ID = new UUID(0L, 0L);

    public SpendTotal {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(scopeId, "scopeId");
        Objects.requireNonNull(period, "period");
        if (nanoUsd < 0 || requests < 0) {
            throw new IllegalArgumentException("Spend totals must not be negative.");
        }
        if ((scope == Scope.SERVER) != SERVER_ID.equals(scopeId)) {
            throw new IllegalArgumentException("Only the server scope uses the server id.");
        }
    }

    /** Whose spend a cap applies to. */
    public enum Scope {
        /** Everything this plugin sends. */
        SERVER,
        /** One player's conversations. */
        PLAYER,
        /** One Core actor, whoever is talking to it. */
        ACTOR
    }

    /** The length of a cap's period. */
    public enum Period {
        /** One UTC day. */
        DAY,
        /** One UTC calendar month. */
        MONTH
    }
}
