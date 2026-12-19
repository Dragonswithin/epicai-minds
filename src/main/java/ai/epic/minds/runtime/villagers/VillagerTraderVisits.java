package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.dialogue.ResidentTravelPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerVisit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Reads travelling traders' trips from Villagers' public village service ({@code villages().visit}
 * and {@code villages().visitors}).
 *
 * <p>A trip is read for the resident's own character, and visitors for the village the resident's
 * own profile names, so this adapter answers only for the one it is asked about. A trip that has
 * ended, or that stands in a state a newer Villagers added, is no trip. A visitor is told with what
 * it brought to sell. Villages are told by the
 * names Villagers keeps for them and items as plain words; a village without a name is left
 * unnamed, never told by its key. Every call needs the server thread and the same enabled
 * Villagers API instance this adapter was built with, and any refusal or failure answers empty.
 * Nothing is cached. It is the one class that names Villagers' trip types.
 */
public final class VillagerTraderVisits implements ResidentTravelPort {
    /** Most lines of goods or wants told of one trip. */
    static final int MAX_LINES = 8;

    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     */
    public VillagerTraderVisits(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public Optional<Trip> tripOf(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        try {
            Optional<VillagerResidentProfile> profile = profile(actorId);
            if (profile.isEmpty()) {
                return Optional.empty();
            }
            ApiResult<VillagerVisit> read = api.villages().visit(profile.orElseThrow().identityId());
            if (read == null || !read.succeeded()) {
                return Optional.empty();
            }
            VillagerVisit visit = read.value().orElseThrow();
            Optional<Stage> stage = stage(visit);
            if (stage.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Trip(stage.orElseThrow(), name(visit.homeVillage()), name(visit.hostVillage()),
                    carried(visit), visit.wanted().stream().limit(MAX_LINES).map(VillagerTraderVisits::words).toList()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public List<Visitor> visitorsWith(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        try {
            Optional<VillagerResidentProfile> profile = profile(actorId);
            if (profile.isEmpty()) {
                return List.of();
            }
            ApiResult<List<VillagerVisit>> read = api.villages().visitors(profile.orElseThrow().villageKey());
            if (read == null || !read.succeeded()) {
                return List.of();
            }
            List<Visitor> visitors = new ArrayList<>();
            for (VillagerVisit visit : read.value().orElseThrow()) {
                UUID trader = visit.trader().identityId();
                if (trader.equals(profile.orElseThrow().identityId()) || visitors.size() >= MAX_LINES) {
                    continue;
                }
                Optional<VillagerResidentProfile> known = api.residents().byIdentity(trader);
                if (known.isPresent()) {
                    visitors.add(new Visitor(known.orElseThrow().identityName(), known.orElseThrow().professionDisplayName(),
                            name(visit.homeVillage()), carried(visit)));
                }
            }
            return visitors;
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    /** What a trader took from home to sell, each line as a count and a thing; at most {@link #MAX_LINES}. */
    private static List<String> carried(VillagerVisit visit) {
        List<String> carried = new ArrayList<>();
        for (ExchangeLine line : visit.carried()) {
            if (carried.size() < MAX_LINES) {
                carried.add(line.amount() + " " + words(line.item()));
            }
        }
        return carried;
    }

    private Optional<VillagerResidentProfile> profile(UUID actorId) {
        if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
            return Optional.empty();
        }
        return api.residents().byActor(new ActorId(actorId));
    }

    /** A trip under way; one that has ended, or whose state this build does not know, is none. */
    private static Optional<Stage> stage(VillagerVisit visit) {
        return switch (visit.state()) {
            case OUTBOUND -> Optional.of(Stage.OUTBOUND);
            case VISITING -> Optional.of(Stage.VISITING);
            case RETURNING -> Optional.of(Stage.RETURNING);
            default -> Optional.empty();
        };
    }

    /** The name Villagers keeps for a village, or empty when it has none or cannot be read. */
    private Optional<String> name(String villageKey) {
        ApiResult<Optional<String>> read = api.villages().name(villageKey);
        return read != null && read.succeeded() ? read.value().orElseThrow() : Optional.empty();
    }

    /** {@code minecraft:oak_log} becomes {@code oak log}. */
    private static String words(ItemKey item) {
        String key = item.value();
        return key.substring(key.indexOf(':') + 1).replace('_', ' ').toLowerCase(Locale.ROOT);
    }
}
