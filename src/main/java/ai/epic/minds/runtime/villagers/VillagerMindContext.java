package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiOutcome;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable Villagers character facts captured for EpicAI-Minds' language and memory work.
 *
 * <p>{@link VillagerContextReader} projects the public Villagers API on the server thread;
 * consumers may carry this value to background work without retaining Villagers implementation
 * types or Bukkit objects. Character identity names the person, while actor identity names a
 * reusable population slot. Name, profession, and gender remain Villagers-owned profile facts;
 * this projection supplies no local catalog or inferred defaults. A recorded profile is not
 * evidence that its character is alive.
 * Missing activity remains unknown with its own outcome and code, even when that outcome is
 * {@link ApiOutcome#NOT_FOUND}. Successful activity is cached evidence, potentially 40 ticks
 * old, and cannot authorize dialogue publication or establish that an activity completed.
 * The {@link Wishlist} likewise keeps its own read outcome: a failed read is unknown, never an
 * empty list, and a listed wish is something the resident lacks, not a promise of supply.
 *
 * @param actorId Core actor UUID associated with the roster character
 * @param characterId Villagers character UUID; changes when the resident is replaced
 * @param displayName recorded character name
 * @param profession canonical profession identifier
 * @param gender canonical Villagers gender identifier
 * @param village recorded village key
 * @param schedule Villagers schedule enum name, describing policy rather than observed work
 * @param activity optional observed activity; absent evidence has no invented defaults
 * @param activityOutcome outcome of the independent activity read
 * @param activityCode bounded machine-readable activity outcome code, without provider messages
 * @param professionLabel Villagers' display label for the profession, such as {@code Stone Mason}
 * @param neighbours other recorded residents of the same village, at most {@link #MAX_NEIGHBOURS},
 *     in Villagers' bed-slot order; recorded is not proof of life
 * @param wishlist what the resident needs or wants and does not carry
 * @param policyIntent separately captured owner reservations, never physical execution
 * @param recordedAt when Villagers recorded this character, which is when it came to live in its
 *     village; empty where the projection did not read it
 */
public record VillagerMindContext(
        UUID actorId,
        UUID characterId,
        String displayName,
        String profession,
        String gender,
        String village,
        String schedule,
        Optional<Activity> activity,
        ApiOutcome activityOutcome,
        String activityCode,
        String professionLabel,
        List<Neighbour> neighbours,
        Wishlist wishlist,
        Optional<Instant> recordedAt,
        ResidentPolicyIntent policyIntent,
        Optional<ResidentHomeStorage> homeStorage
) {
    /** The most fellow residents a context carries. */
    public static final int MAX_NEIGHBOURS = 12;

    /** A profile with no profession label, neighbours, read wishlist or recording time. */
    public VillagerMindContext(UUID actorId, UUID characterId, String displayName, String profession, String gender,
                               String village, String schedule, Optional<Activity> activity,
                               ApiOutcome activityOutcome, String activityCode) {
        this(actorId, characterId, displayName, profession, gender, village, schedule, activity, activityOutcome,
                activityCode, profession, List.of(), Wishlist.NOT_READ, Optional.empty(), ResidentPolicyIntent.UNKNOWN);
    }

    /** Captured character context without a personal home-storage observation. */
    public VillagerMindContext(UUID actorId, UUID characterId, String displayName, String profession, String gender,
                               String village, String schedule, Optional<Activity> activity, ApiOutcome activityOutcome,
                               String activityCode, String professionLabel, List<Neighbour> neighbours, Wishlist wishlist,
                               Optional<Instant> recordedAt, ResidentPolicyIntent policyIntent) {
        this(actorId, characterId, displayName, profession, gender, village, schedule, activity, activityOutcome, activityCode,
                professionLabel, neighbours, wishlist, recordedAt, policyIntent, Optional.empty());
    }

    /** Requires identity and explicit, consistent activity availability. */
    public VillagerMindContext {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(characterId, "characterId");
        displayName = requireText(displayName, "displayName");
        profession = requireText(profession, "profession");
        gender = requireText(gender, "gender");
        village = requireText(village, "village");
        schedule = requireText(schedule, "schedule");
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(activityOutcome, "activityOutcome");
        activityCode = requireText(activityCode, "activityCode");
        professionLabel = requireText(professionLabel, "professionLabel");
        neighbours = List.copyOf(neighbours);
        if (neighbours.size() > MAX_NEIGHBOURS) {
            throw new IllegalArgumentException("Too many neighbours.");
        }
        Objects.requireNonNull(wishlist, "wishlist");
        Objects.requireNonNull(recordedAt, "recordedAt");
        Objects.requireNonNull(policyIntent, "policyIntent");
        Objects.requireNonNull(homeStorage, "homeStorage");
        homeStorage.ifPresent(observation -> {
            if (!actorId.equals(observation.actorId()) || !characterId.equals(observation.characterId())) {
                throw new IllegalArgumentException("Home-storage observation belongs to a different resident.");
            }
        });
        if (activityCode.length() > 96 || activityOutcome == ApiOutcome.ACCEPTED
                || activity.isPresent() != (activityOutcome == ApiOutcome.SUCCESS)) {
            throw new IllegalArgumentException("Activity evidence requires a consistent read outcome.");
        }
    }

    /**
     * Another recorded resident of the same village.
     *
     * @param characterId that resident's character UUID
     * @param name its recorded name
     * @param professionLabel its profession's display label
     */
    public record Neighbour(UUID characterId, String name, String professionLabel) {
        public Neighbour {
            Objects.requireNonNull(characterId, "characterId");
            name = requireText(name, "name");
            professionLabel = requireText(professionLabel, "professionLabel");
        }
    }

    /**
     * The outcome of one wishlist read and, when it succeeded, the wishes it listed.
     *
     * @param outcome {@link ApiOutcome#SUCCESS} or the read's failure outcome, never {@code ACCEPTED}
     * @param code bounded machine-readable outcome code, without provider messages
     * @param wishes at most {@link #MAX_WISHES}, needs before wants; empty unless the read succeeded
     */
    public record Wishlist(ApiOutcome outcome, String code, List<Wish> wishes) {
        /** The most wishes a context carries. */
        public static final int MAX_WISHES = 8;
        /** No wishlist was read, as for contexts built without one. */
        public static final Wishlist NOT_READ =
                new Wishlist(ApiOutcome.UNAVAILABLE, "villagers_wishlist_not_read", List.of());

        /** Requires a consistent outcome and a bounded, needs-first list. */
        public Wishlist {
            Objects.requireNonNull(outcome, "outcome");
            code = requireText(code, "code");
            wishes = List.copyOf(wishes);
            if (code.length() > 96 || outcome == ApiOutcome.ACCEPTED || wishes.size() > MAX_WISHES
                    || (outcome != ApiOutcome.SUCCESS && !wishes.isEmpty())) {
                throw new IllegalArgumentException("Wishlist evidence requires a consistent, bounded read.");
            }
            for (int index = 1; index < wishes.size(); index++) {
                if (!wishes.get(index - 1).need() && wishes.get(index).need()) {
                    throw new IllegalArgumentException("Wishlist lists needs before wants.");
                }
            }
        }
    }

    /**
     * One thing the resident lacks, projected from Villagers' {@code VillagerWish}.
     *
     * @param need whether Villagers marks it a need rather than a want
     * @param purpose Villagers wish purpose enum name, such as {@code WEAPON}
     * @param items namespaced item keys that would fill it, preferred first, 1 to {@link #MAX_ITEMS}
     * @param wanted how many the resident wants to carry
     * @param held how many it carried at Villagers' last refresh, below {@code wanted}
     * @param reason Villagers' short English phrase, such as {@code a guard needs a weapon}
     */
    public record Wish(boolean need, String purpose, List<String> items, int wanted, int held, String reason) {
        /** The most accepted items a wish carries. */
        public static final int MAX_ITEMS = 4;

        /** Requires named items and a wish that still lacks something. */
        public Wish {
            purpose = requireText(purpose, "purpose");
            items = List.copyOf(items);
            items.forEach(item -> requireText(item, "item"));
            reason = requireText(reason, "reason");
            if (items.isEmpty() || items.size() > MAX_ITEMS || held < 0 || held >= wanted || reason.length() > 160) {
                throw new IllegalArgumentException("A wish names 1.." + MAX_ITEMS + " items and lacks at least one.");
            }
        }

        /** How many more the resident wants. */
        public int missing() {
            return wanted - held;
        }
    }

    /**
     * Cached resident activity without mutable entities or provider implementation types.
     *
     * @param lifecycle Core lifecycle enum name at reconciliation
     * @param bodyPresent whether the reconciliation observed a body, not current liveness
     * @param phase Villagers daily phase enum name at reconciliation
     * @param onDuty guard duty evidence at reconciliation
     * @param occupation Villagers occupation enum name at the activity read
     * @param capturedTick server tick of reconciliation, not wall-clock time or a context revision
     * @param visitTarget the village feature kind being visited while {@code VISITING}
     * @param inBed whether Core reported the resident lying in its own bed at reconciliation
     */
    public record Activity(
            String lifecycle,
            boolean bodyPresent,
            String phase,
            boolean onDuty,
            String occupation,
            long capturedTick,
            Optional<String> visitTarget,
            boolean inBed
    ) {
        /** The original activity without a visit target or bed state. */
        public Activity(String lifecycle, boolean bodyPresent, String phase, boolean onDuty, String occupation,
                        long capturedTick) {
            this(lifecycle, bodyPresent, phase, onDuty, occupation, capturedTick, Optional.empty(), false);
        }

        /** Requires explicit state names without assuming a known provider enum generation. */
        public Activity {
            lifecycle = requireText(lifecycle, "lifecycle");
            phase = requireText(phase, "phase");
            occupation = requireText(occupation, "occupation");
            Objects.requireNonNull(visitTarget, "visitTarget");
        }
    }

    private static String requireText(String text, String name) {
        Objects.requireNonNull(text, name);
        if (text.isBlank()) {
            throw new IllegalArgumentException(name + " must contain text.");
        }
        return text;
    }
}
