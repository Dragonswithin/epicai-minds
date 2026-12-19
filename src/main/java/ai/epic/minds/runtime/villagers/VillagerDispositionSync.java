package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.dialogue.PersonaTraits;
import ai.epic.minds.runtime.dialogue.ResidentNaturePort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerResidentProfile;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Gives Villagers each resident's implemented dispositions, through its public
 * disposition service ({@code dispositions()}).
 *
 * <p>Each pass walks Villagers' roster. A character Villagers holds no disposition from anyone
 * for is given every disposition this plugin hands over ({@link #GIVEN}), each from the trait of
 * the same name in that character's {@link PersonaTraits}. A character whose set this plugin made
 * earlier and which lacks one of them, as every set made before shrewdness was handed over does,
 * is given the missing ones with the stored ones as they stand, since Villagers replaces a
 * character's whole set at a time. A set that holds them all, or that names another holder, is
 * left alone, so a pass over a settled village writes nothing and a value changed since it was
 * given is not overwritten. Villagers forgets a character's values when it dies or is
 * replaced, so the replacement is picked up by the next pass with its own nature. At most
 * {@link #MAX_WRITES} characters are written in one pass, because Villagers stores each on the
 * calling thread.
 *
 * <p>Villagers applies the values in its own passes: what a resident shares with a neighbour,
 * what it keeps back from a player's request, how long it stops to greet, what it asks in a
 * trade with a player or a neighbour. Nothing here runs for each trade, and no model is called.
 * Every pass needs the server thread and the same enabled Villagers API instance this adapter was
 * built with; otherwise it does nothing. A refused or failed write is skipped and tried again on
 * a later pass.
 */
public final class VillagerDispositionSync implements ResidentNaturePort {
    /** Most characters written in one pass. */
    static final int MAX_WRITES = 16;
    /**
     * The dispositions this plugin hands over, each from the {@link PersonaTraits.Trait} of the
     * same name.
     */
    static final List<VillagerDisposition> GIVEN = List.of(VillagerDisposition.GENEROSITY,
            VillagerDisposition.SOCIABILITY, VillagerDisposition.SHREWDNESS,
            VillagerDisposition.COURAGE, VillagerDisposition.DILIGENCE, VillagerDisposition.TRUST);

    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     */
    public VillagerDispositionSync(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public int sync() {
        int written = 0;
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return 0;
            }
            VillagerDispositionService dispositions = api.dispositions();
            for (VillagerResidentProfile resident : api.residents().residents()) {
                if (written == MAX_WRITES) {
                    break;
                }
                ApiResult<VillagerDispositions> current = dispositions.get(resident.identityId());
                if (current == null || !current.succeeded()) {
                    continue;
                }
                VillagerDispositions held = current.value().orElseThrow();
                if (held.setBy().isPresent() && !VillagerDispositionService.HOLDER.equals(held.setBy().orElseThrow())) {
                    continue;
                }
                Map<VillagerDisposition, Double> values = new EnumMap<>(VillagerDisposition.class);
                values.putAll(held.values());
                PersonaTraits traits = PersonaTraits.of(resident.identityId());
                boolean missing = false;
                for (VillagerDisposition disposition : GIVEN) {
                    if (!values.containsKey(disposition)) {
                        values.put(disposition, traits.level(PersonaTraits.Trait.valueOf(disposition.name())).value());
                        missing = true;
                    }
                }
                if (!missing) {
                    continue;
                }
                ApiResult<VillagerDispositions> set =
                        dispositions.set(VillagerDispositionService.HOLDER, resident.identityId(), values);
                if (set != null && set.succeeded()) {
                    written++;
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            // A later pass tries again; a resident without a nature behaves as Villagers' default.
        }
        return written;
    }
}
