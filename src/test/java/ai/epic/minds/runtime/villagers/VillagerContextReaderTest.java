package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.api.VillagersApiVersion;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for Villagers context admission, owned profile facts, and unknown evidence.
 *
 * <p>Only public provider services and records are mocked. No Villagers runtime, Paper server,
 * model, database, or network is started. The tests verify EpicAI-Minds' consumer policy, not
 * the provider's resident or activity implementation. Entity lookups must agree with a fresh
 * actor roster capture; they never establish body liveness. Names, profession, and gender are
 * projected from each current profile without local inference or cached substitutions. The roster
 * lists recorded residents and says why it cannot.
 */
final class VillagerContextReaderTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerResidentService residents = mock(VillagerResidentService.class);
    private final VillagerResidentProfile profile = mock(VillagerResidentProfile.class);
    private final VillagerResidentActivity activity = mock(VillagerResidentActivity.class);
    private final ActorId actorId = ActorId.random();
    private final UUID characterId = UUID.randomUUID();
    private final VillagerContextReader reader = new VillagerContextReader(api, () -> true);

    @BeforeEach
    void existingCharacter() {
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 0));
        when(api.residents()).thenReturn(residents);
        when(residents.byActor(actorId)).thenReturn(Optional.of(profile));
        when(profile.actorId()).thenReturn(actorId);
        when(profile.identityId()).thenReturn(characterId);
        when(profile.identityName()).thenReturn("Mara");
        when(profile.professionId()).thenReturn("stone_mason");
        when(profile.professionDisplayName()).thenReturn("Stone Mason");
        when(profile.genderId()).thenReturn("female");
        when(profile.villageKey()).thenReturn("village-west");
        // The v1 public record exposes a schedule enum outside the versioned API package.
        // Select its first declared value without importing that implementation type.
        when(profile.scheduleKind()).thenAnswer(invocation ->
                invocation.getMethod().getReturnType().getEnumConstants()[0]);
        when(residents.activity(actorId)).thenReturn(ApiResult.success(activity));
        when(activity.actorId()).thenReturn(actorId);
        when(activity.identityId()).thenReturn(characterId);
        when(activity.lifecycleState()).thenReturn(ActorLifecycleState.ACTIVE);
        when(activity.bodyPresent()).thenReturn(true);
        when(activity.phase()).thenAnswer(invocation ->
                invocation.getMethod().getReturnType().getEnumConstants()[0]);
        when(activity.onDuty()).thenReturn(false);
        when(activity.occupation()).thenReturn(VillagerOccupation.IDLE);
        when(activity.capturedTick()).thenReturn(140L);
    }

    @Test
    void homeReadIsVersionAndCharacterScopedAndPreservesACompleteHistoricalObservation() {
        assertTrue(reader.capture(actorId.value()).value().orElseThrow().homeStorage().isEmpty());
        verify(residents, never()).homeStorage(any(), any());
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 8));
        var seen = java.time.Instant.parse("2026-11-01T12:00:00Z");
        for (var items : java.util.List.of(java.util.Map.<String, Integer>of(), java.util.Map.of("minecraft:coal", 7))) {
            when(residents.homeStorage(actorId, characterId)).thenReturn(ApiResult.success(
                    new ai.epic.villagers.api.VillagerHomeStorageObservation(actorId, characterId, seen, items)));
            var fact = reader.capture(actorId.value()).value().orElseThrow().homeStorage().orElseThrow();
            assertEquals(items, fact.items());
            assertEquals(seen, fact.observedAt());
        }
        when(residents.homeStorage(actorId, characterId)).thenReturn(ApiResult.success(
                new ai.epic.villagers.api.VillagerHomeStorageObservation(actorId, UUID.randomUUID(), seen, java.util.Map.of())));
        assertTrue(reader.capture(actorId.value()).value().orElseThrow().homeStorage().isEmpty());
        when(residents.homeStorage(actorId, characterId)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "claim_lost", "Unavailable"));
        assertTrue(reader.capture(actorId.value()).value().orElseThrow().homeStorage().isEmpty());
    }

    @Test
    void offThreadCaptureNeverTouchesProvider() {
        AtomicBoolean availabilityChecked = new AtomicBoolean();
        ApiResult<VillagerMindContext> result =
                new VillagerContextReader(api, () -> false, () -> {
                    availabilityChecked.set(true);
                    return true;
                }).capture(actorId.value());

        assertEquals(ApiOutcome.UNAVAILABLE, result.outcome());
        assertEquals("server_thread_required", result.code());
        assertFalse(availabilityChecked.get());
        verifyNoInteractions(api, residents, profile, activity);
    }

    @Test
    void disabledOrReplacedProviderIsRejectedBeforeRetainedApiReads() {
        VillagerContextReader unavailable = new VillagerContextReader(api, () -> true, () -> false);

        ApiResult<VillagerMindContext> result = unavailable.capture(actorId.value());

        assertEquals(ApiOutcome.UNAVAILABLE, result.outcome());
        assertEquals("villagers_service_unavailable", result.code());
        verifyNoInteractions(api, residents, profile, activity);
    }

    @Test
    void retainedReaderRechecksAvailabilityForEveryCapture() {
        AtomicBoolean available = new AtomicBoolean(true);
        VillagerContextReader retained = new VillagerContextReader(api, () -> true, available::get);
        assertTrue(retained.capture(actorId.value()).succeeded());

        available.set(false);

        assertEquals("villagers_service_unavailable", retained.capture(actorId.value()).code());
        verify(api).apiVersion();
        verify(api).residents();
        verify(residents).byActor(actorId);
        verify(residents).activity(actorId);
        verify(residents).residentsOf("village-west");
        verify(residents).wishlist(actorId);
        verify(residents).policyActivity(actorId);
        verifyNoMoreInteractions(api, residents);
    }

    @Test
    void availabilityExceptionIsGenericAndDoesNotReadRetainedProvider() {
        VillagerContextReader unavailable = new VillagerContextReader(api, () -> true, () -> {
            throw new IllegalStateException("private lifecycle detail");
        });

        ApiResult<VillagerMindContext> result = unavailable.capture(actorId.value());

        assertEquals(ApiOutcome.UNAVAILABLE, result.outcome());
        assertFalse(result.toString().contains("private lifecycle detail"));
        verifyNoInteractions(api, residents, profile, activity);
    }

    @Test
    void incompatibleVersionStopsBeforeResidentReads() {
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(7, 0));

        assertEquals("villagers_api_incompatible", reader.capture(actorId.value()).code());
        verify(api, never()).residents();
        verifyNoInteractions(residents, profile, activity);
    }

    @Test
    void anOlderMajorOfVillagersIsIncompatible() {
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(2, 20));

        assertEquals("villagers_api_incompatible", reader.capture(actorId.value()).code());
        verifyNoInteractions(residents);
    }

    @Test
    void anOwnerWithTheBedlessGuestNightExceptionIsRefusedBeforeResidentReads() {
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(3, 17));

        assertEquals("villagers_api_incompatible", reader.capture(actorId.value()).code());
        verify(api, never()).residents();
        verifyNoInteractions(residents, profile, activity);
    }

    @Test
    void absentRosterCharacterDoesNotReadActivity() {
        when(residents.byActor(actorId)).thenReturn(Optional.empty());

        assertEquals(ApiOutcome.NOT_FOUND, reader.capture(actorId.value()).outcome());
        verify(residents, never()).activity(actorId);
    }

    @Test
    void captureProjectsCharacterIdentityAndOnlyReadFacts() {
        VillagerMindContext context = reader.capture(actorId.value()).value().orElseThrow();

        assertEquals(actorId.value(), context.actorId());
        assertEquals(characterId, context.characterId());
        assertEquals("Mara", context.displayName());
        assertEquals("stone_mason", context.profession());
        assertEquals("female", context.gender());
        assertEquals("village-west", context.village());
        assertEquals("STANDARD", context.schedule());
        assertEquals(ApiOutcome.SUCCESS, context.activityOutcome());
        assertEquals("ok", context.activityCode());
        assertEquals(new VillagerMindContext.Activity("ACTIVE", true, "ACTIVE", false,
                "IDLE", 140L), context.activity().orElseThrow());
        verify(api).apiVersion();
        verify(api).residents();
        verify(residents).byActor(actorId);
        verify(residents).activity(actorId);
        verify(residents).residentsOf("village-west");
        verify(residents).wishlist(actorId);
        verify(residents).policyActivity(actorId);
        verifyNoMoreInteractions(api, residents);
    }

    @Test
    void theRosterNamesEveryRecordedResidentAndReadsNoActivity() {
        when(residents.residents()).thenReturn(List.of(profile));

        assertEquals(List.of(new RosterResident(characterId, actorId.value(), "Mara", "Stone Mason", "village-west")),
                reader.roster().value().orElseThrow());
        verify(residents).residents();
        verifyNoMoreInteractions(residents);
    }

    @Test
    void theRosterSaysWhyItNamesNobody() {
        assertEquals("server_thread_required", new VillagerContextReader(api, () -> false, () -> true).roster().code());
        assertEquals("villagers_service_unavailable", new VillagerContextReader(api, () -> true, () -> false).roster().code());
        verifyNoInteractions(api, residents);
        when(residents.residents()).thenThrow(new IllegalStateException("private roster detail"));
        assertEquals("villagers_context_unavailable", reader.roster().code());
        assertFalse(reader.roster().toString().contains("private roster detail"));
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(2, 20));
        assertEquals("villagers_api_incompatible", reader.roster().code());
    }

    @Test
    void genderComesFromEachProfileCaptureWithoutNameBasedInference() {
        assertEquals("female", reader.capture(actorId.value()).value().orElseThrow().gender());
        when(profile.genderId()).thenReturn("male");

        VillagerMindContext context = reader.capture(actorId.value()).value().orElseThrow();

        assertEquals("Mara", context.displayName());
        assertEquals("male", context.gender());
    }

    @Test
    void missingActivityDoesNotEraseRecordedCharacterOrInventLiveness() {
        when(residents.activity(actorId)).thenReturn(ApiResult.failure(
                ApiOutcome.NOT_FOUND, "resident_not_found", "Provider-specific private detail"));

        VillagerMindContext context = reader.capture(actorId.value()).value().orElseThrow();

        assertEquals(characterId, context.characterId());
        assertEquals("female", context.gender());
        assertTrue(context.activity().isEmpty());
        assertEquals(ApiOutcome.NOT_FOUND, context.activityOutcome());
        assertEquals("resident_not_found", context.activityCode());
        assertFalse(context.toString().contains("private detail"));
    }

    @Test
    void wrongProfileActorStopsBeforeActivity() {
        when(profile.actorId()).thenReturn(ActorId.random());

        ApiResult<VillagerMindContext> result = reader.capture(actorId.value());

        assertEquals(ApiOutcome.CONFLICT, result.outcome());
        assertEquals("villagers_profile_actor_mismatch", result.code());
        verify(residents, never()).activity(actorId);
    }

    @Test
    void activityForReplacedCharacterRejectsEntireCapture() {
        when(activity.identityId()).thenReturn(UUID.randomUUID());

        ApiResult<VillagerMindContext> result = reader.capture(actorId.value());

        assertEquals(ApiOutcome.CONFLICT, result.outcome());
        assertEquals("villagers_activity_identity_mismatch", result.code());
        assertTrue(result.value().isEmpty());
    }

    @Test
    void activityForDifferentActorRejectsEntireCapture() {
        when(activity.actorId()).thenReturn(ActorId.random());

        assertEquals("villagers_activity_identity_mismatch", reader.capture(actorId.value()).code());
    }

    @Test
    void activityExceptionRetainsProfileWithoutExceptionData() {
        when(residents.activity(actorId)).thenThrow(new IllegalStateException("private provider data"));

        VillagerMindContext context = reader.capture(actorId.value()).value().orElseThrow();

        assertEquals(characterId, context.characterId());
        assertTrue(context.activity().isEmpty());
        assertEquals(ApiOutcome.UNAVAILABLE, context.activityOutcome());
        assertEquals("villagers_activity_unavailable", context.activityCode());
        assertFalse(context.toString().contains("private provider data"));
    }

    @Test
    void asynchronousAcceptanceIsNotObservedEvidence() {
        when(residents.activity(actorId)).thenReturn(ApiResult.accepted(activity));

        VillagerMindContext context = reader.capture(actorId.value()).value().orElseThrow();

        assertTrue(context.activity().isEmpty());
        assertEquals(ApiOutcome.UNAVAILABLE, context.activityOutcome());
        assertEquals("villagers_activity_pending", context.activityCode());
        verifyNoInteractions(activity);
    }

    @Test
    void profileExceptionFailsWithGenericUnavailable() {
        when(residents.byActor(actorId)).thenThrow(new IllegalStateException("private provider data"));

        ApiResult<VillagerMindContext> result = reader.capture(actorId.value());

        assertEquals(ApiOutcome.UNAVAILABLE, result.outcome());
        assertEquals("villagers_context_unavailable", result.code());
        assertFalse(result.toString().contains("private provider data"));
        verify(residents, never()).activity(actorId);
    }

    @Test
    void entityAdmissionChecksThreadAvailabilityAndVersionBeforeLookup() {
        UUID entityId = UUID.randomUUID();
        assertEquals("server_thread_required", new VillagerContextReader(api, () -> false)
                .captureEntity(entityId).code());
        assertEquals("villagers_service_unavailable", new VillagerContextReader(api, () -> true, () -> false)
                .captureEntity(entityId).code());
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(7, 0));
        assertEquals("villagers_api_incompatible", reader.captureEntity(entityId).code());
        verifyNoInteractions(residents, profile, activity);
    }

    @Test
    void nullEntityIsTypedInvalidWithoutProviderReads() {
        assertEquals(ApiOutcome.INVALID, reader.captureEntity(null).outcome());
        assertEquals("entity_required", reader.captureEntity(null).code());
        verifyNoInteractions(api, residents, profile, activity);
    }

    @Test
    void missingEntityDoesNotAttemptRosterOrActivityRead() {
        UUID entityId = UUID.randomUUID();
        when(residents.byEntity(entityId)).thenReturn(Optional.empty());

        ApiResult<VillagerMindContext> result = reader.captureEntity(entityId);

        assertEquals(ApiOutcome.NOT_FOUND, result.outcome());
        assertEquals("villagers_entity_not_found", result.code());
        verify(residents, never()).byActor(actorId);
        verify(residents, never()).activity(actorId);
    }

    @Test
    void entityCaptureUsesCurrentRosterNameAndPreservesMissingActivity() {
        UUID entityId = UUID.randomUUID();
        VillagerResidentProfile indexed = mock(VillagerResidentProfile.class);
        when(indexed.actorId()).thenReturn(actorId);
        when(indexed.identityId()).thenReturn(characterId);
        when(indexed.identityName()).thenReturn("Old name");
        when(residents.byEntity(entityId)).thenReturn(Optional.of(indexed));
        when(residents.activity(actorId)).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "resident_not_observed", "No current body observed"));

        VillagerMindContext context = reader.captureEntity(entityId).value().orElseThrow();

        assertEquals(characterId, context.characterId());
        assertEquals("Mara", context.displayName());
        assertTrue(context.activity().isEmpty());
        assertEquals(ApiOutcome.UNAVAILABLE, context.activityOutcome());
        verify(indexed, never()).identityName();
        verify(residents).byActor(actorId);
    }

    @Test
    void staleEntityCharacterCannotResolveReplacementUnderSameActor() {
        UUID entityId = UUID.randomUUID();
        VillagerResidentProfile indexed = mock(VillagerResidentProfile.class);
        when(indexed.actorId()).thenReturn(actorId);
        when(indexed.identityId()).thenReturn(UUID.randomUUID());
        when(residents.byEntity(entityId)).thenReturn(Optional.of(indexed));

        ApiResult<VillagerMindContext> result = reader.captureEntity(entityId);

        assertEquals(ApiOutcome.CONFLICT, result.outcome());
        assertEquals("villagers_entity_identity_mismatch", result.code());
        assertTrue(result.value().isEmpty());
    }

    @Test
    void entityCaptureRejectsMissingOrWrongActorRoster() {
        UUID entityId = UUID.randomUUID();
        when(residents.byEntity(entityId)).thenReturn(Optional.of(profile));
        when(residents.byActor(actorId)).thenReturn(Optional.empty());
        assertEquals(ApiOutcome.NOT_FOUND, reader.captureEntity(entityId).outcome());
        VillagerResidentProfile wrong = mock(VillagerResidentProfile.class);
        when(wrong.actorId()).thenReturn(ActorId.random());
        when(residents.byActor(actorId)).thenReturn(Optional.of(wrong));
        assertEquals("villagers_profile_actor_mismatch", reader.captureEntity(entityId).code());
        verify(residents, never()).activity(actorId);
    }

    @Test
    void entityProviderExceptionsBecomeGenericUnavailable() {
        UUID entityId = UUID.randomUUID();
        when(residents.byEntity(entityId)).thenThrow(new IllegalStateException("private entity details"));

        ApiResult<VillagerMindContext> result = reader.captureEntity(entityId);

        assertEquals(ApiOutcome.UNAVAILABLE, result.outcome());
        assertEquals("villagers_context_unavailable", result.code());
        assertFalse(result.toString().contains("private entity details"));
        verify(residents, never()).byActor(actorId);
    }

    @Test
    void eventAttributionNamesTheCharacterAliveAtTheEvent() {
        when(profile.createdAtMillis()).thenReturn(1_000L);

        assertEquals(characterId, reader.residentAt(actorId.value(), Instant.ofEpochMilli(1_000L)).value().orElseThrow().characterId());
        assertEquals(characterId, reader.residentAt(actorId.value(), Instant.ofEpochMilli(5_000L)).value().orElseThrow().characterId());
    }

    @Test
    void eventOlderThanTheCurrentCharacterIsNeverGivenToTheReplacement() {
        when(profile.createdAtMillis()).thenReturn(5_000L);

        ApiResult<AttributedResident> attributed = reader.residentAt(actorId.value(), Instant.ofEpochMilli(4_999L));
        assertEquals(ApiOutcome.NOT_FOUND, attributed.outcome());
        assertEquals("villagers_character_newer_than_event", attributed.code());
    }

    @Test
    void eventAttributionOffThreadOrWithoutProviderIsUnavailable() {
        assertEquals("server_thread_required", new VillagerContextReader(api, () -> false)
                .residentAt(actorId.value(), Instant.EPOCH).code());
        assertEquals(ApiOutcome.UNAVAILABLE, new VillagerContextReader(api, () -> true, () -> false)
                .residentAt(actorId.value(), Instant.EPOCH).outcome());
    }

    @Test
    void neighboursAreTheVillagesOtherResidentsWithinTheBound() {
        List<VillagerResidentProfile> village = new java.util.ArrayList<>(List.of(profile));
        for (int index = 0; index < VillagerMindContext.MAX_NEIGHBOURS + 3; index++) {
            VillagerResidentProfile other = mock(VillagerResidentProfile.class);
            when(other.identityId()).thenReturn(UUID.randomUUID());
            when(other.identityName()).thenReturn("Neighbour " + index);
            when(other.professionDisplayName()).thenReturn("Farmer");
            village.add(other);
        }
        when(residents.residentsOf("village-west")).thenReturn(village);

        VillagerMindContext captured = reader.capture(actorId.value()).value().orElseThrow();
        assertEquals(VillagerMindContext.MAX_NEIGHBOURS, captured.neighbours().size());
        assertEquals("Neighbour 0", captured.neighbours().getFirst().name());
        assertTrue(captured.neighbours().stream().noneMatch(other -> other.characterId().equals(characterId)));
        assertEquals("Stone Mason", captured.professionLabel());
    }

    @Test
    void wishlistListsNeedsFirstWithinTheBoundsAndKeepsReasons() {
        List<VillagerWish> listed = new java.util.ArrayList<>();
        listed.add(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.ARMOR,
                List.of(new ItemKey("minecraft:leather_helmet")), 1, 0, "a guard wants armour"));
        for (int index = 0; index < VillagerMindContext.Wishlist.MAX_WISHES + 2; index++) {
            listed.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.FOOD,
                    List.of(new ItemKey("minecraft:bread"), new ItemKey("minecraft:apple"),
                            new ItemKey("minecraft:carrot"), new ItemKey("minecraft:potato"),
                            new ItemKey("minecraft:beetroot")), 4, 1, "a resident needs food"));
        }
        when(residents.wishlist(actorId)).thenReturn(ApiResult.success(listed));

        VillagerMindContext.Wishlist wishlist = reader.capture(actorId.value()).value().orElseThrow().wishlist();
        assertEquals(ApiOutcome.SUCCESS, wishlist.outcome());
        assertEquals(VillagerMindContext.Wishlist.MAX_WISHES, wishlist.wishes().size());
        assertTrue(wishlist.wishes().stream().allMatch(VillagerMindContext.Wish::need));
        VillagerMindContext.Wish first = wishlist.wishes().getFirst();
        assertEquals("FOOD", first.purpose());
        assertEquals(List.of("minecraft:bread", "minecraft:apple", "minecraft:carrot", "minecraft:potato"),
                first.items());
        assertEquals(3, first.missing());
        assertEquals("a resident needs food", first.reason());
    }

    @Test
    void wishlistFailuresStayUnknownAndKeepTheProfile() {
        when(residents.wishlist(actorId)).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "resident_capture_incomplete", "private provider message"));
        VillagerMindContext incomplete = reader.capture(actorId.value()).value().orElseThrow();
        assertEquals("Mara", incomplete.displayName());
        assertEquals(new VillagerMindContext.Wishlist(ApiOutcome.UNAVAILABLE, "resident_capture_incomplete",
                List.of()), incomplete.wishlist());

        when(residents.wishlist(actorId)).thenThrow(new IllegalStateException("private provider data"));
        assertEquals("villagers_wishlist_unavailable",
                reader.capture(actorId.value()).value().orElseThrow().wishlist().code());

        VillagerWish overlong = mock(VillagerWish.class);
        when(overlong.kind()).thenReturn(VillagerWishKind.NEED);
        when(overlong.purpose()).thenReturn(VillagerWishPurpose.TOOL);
        when(overlong.accepted()).thenReturn(List.of(new ItemKey("minecraft:stone_pickaxe")));
        when(overlong.wanted()).thenReturn(1);
        when(overlong.reason()).thenReturn("x".repeat(161));
        org.mockito.Mockito.doReturn(ApiResult.success(List.of(overlong))).when(residents).wishlist(actorId);
        VillagerMindContext invalid = reader.capture(actorId.value()).value().orElseThrow();
        assertEquals(ApiOutcome.UNAVAILABLE, invalid.wishlist().outcome());
        assertEquals("villagers_wishlist_invalid", invalid.wishlist().code());
        assertTrue(invalid.wishlist().wishes().isEmpty());
    }
}
