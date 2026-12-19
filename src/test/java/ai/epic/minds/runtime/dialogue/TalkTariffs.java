package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import java.util.Map;

/**
 * Test fixtures for {@link PaidTalk.Tariff}: the tariff EpicAI-Core's shipped {@code config.yml}
 * gives with its economy at base, and markets built on it. The numbers copy Core's
 * {@code economy.factors.minds.*} defaults and the base values of
 * {@code epicai:talk} and the emerald, whose ratio is one; they
 * live here only so that tests can price talk without a Core, never in production code, which
 * reads them from Core through {@link TalkEconomy}.
 */
final class TalkTariffs {
    private TalkTariffs() {
    }

    /** Core's shipped factors at the given operator scale, with talk worth one emerald. */
    static PaidTalk.Tariff shipped(double scalePercent) {
        return new PaidTalk.Tariff(Map.of(Level.VERY_LOW, 1.0, Level.LOW, 1.0, Level.MIDDLE, 2.0, Level.HIGH, 3.0,
                Level.VERY_HIGH, 4.0), 1, 2, 6.25, 64, 64, scalePercent, 1);
    }

    /** Core's shipped factors as they stand, scale 100. */
    static PaidTalk.Tariff shipped() {
        return shipped(100);
    }

    /** A turn in which the character can be paid, carries no coin and asks Core's shipped price. */
    static PaidTalk.Market plain() {
        return market(0, 100);
    }

    /** A turn in which the character can be paid, carrying so many coins, at the given scale. */
    static PaidTalk.Market market(int coinsCarried, double scalePercent) {
        return new PaidTalk.Market(true, coinsCarried, shipped(scalePercent));
    }
}
