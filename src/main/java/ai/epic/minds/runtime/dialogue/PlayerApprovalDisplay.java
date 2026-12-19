package ai.epic.minds.runtime.dialogue;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Private owner-offer presentation; production implementations accept only the native CUSTOM transport. */
public interface PlayerApprovalDisplay {
    boolean show(AgreementButtons.Offer offer, Predicate<AgreementButtons.Offer> current,
                 Consumer<AgreementButtons.Decision> answer);
    void revoke(UUID playerId);
}
