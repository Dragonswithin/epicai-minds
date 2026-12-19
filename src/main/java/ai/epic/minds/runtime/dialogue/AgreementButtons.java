package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.chat.MindsChatPresentation;
import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

/** Presents the owner's exact terms and any confirmed drop alternative privately on the Paper thread, and forwards one native button decision. */
public final class AgreementButtons implements Listener, PlayerApprovalDisplay, AutoCloseable {
    static final Duration MAX_LIFETIME = Duration.ofSeconds(60);
    static final int MAX_PENDING = 256;
    private static final String NAMESPACE = "epicai-minds", PREFIX = "agreement/";
    private final Server server;
    private final BooleanSupplier available;
    private final MindsChatPresentation style;
    private final Clock clock;
    private final Map<UUID, Pending> waiting = new HashMap<>();
    private final Map<UUID, Instant> used = new HashMap<>();
    private boolean closed;

    /** The real owner supplies the id, exact original action and expiry; no model supplies any field. */
    public record Offer(UUID id, DialogueTarget target, ResidentActionPort.Ask ask, Instant expiresAt,
                        Optional<PaidTalk.Offer> information, boolean acceptsGroundGift) {
        public Offer(UUID id, DialogueTarget target, ResidentActionPort.Ask ask, Instant expiresAt, Optional<PaidTalk.Offer> information) {
            this(id, target, ask, expiresAt, information, false);
        }
        public Offer {
            Objects.requireNonNull(id); Objects.requireNonNull(target); Objects.requireNonNull(ask);
            Objects.requireNonNull(expiresAt);
            Objects.requireNonNull(information);
            if (acceptsGroundGift && (information.isPresent() || ask.kind() != ResidentActionPort.Kind.TAKE
                    || ask.playerGives().size() != 1 || !ask.residentGives().isEmpty())) {
                throw new IllegalArgumentException("Only an owner's single-line free gift can accept a directed drop.");
            }
            if (!target.actorId().equals(ask.actorId()) || !target.characterId().equals(ask.characterId())
                    || !target.playerId().equals(ask.playerId())
                    || !ask.kind().takesFromPlayer() || ask.kind() == ResidentActionPort.Kind.TRADE
                    || ask.kind() == ResidentActionPort.Kind.SELL_FROM_STORE) {
                throw new IllegalArgumentException("Only an exact unapproved non-merchant owner offer can have chat buttons.");
            }
            if (information.isPresent() && (ask.kind() != ResidentActionPort.Kind.TAKE || !ask.residentGives().isEmpty()
                    || !ask.playerGives().equals(java.util.List.of(new ResidentActionPort.Stack(PaidTalk.COIN,
                    information.orElseThrow().emeralds()))))) {
                throw new IllegalArgumentException("Paid information must display its exact code-owned payment and subject.");
            }
        }
    }

    /** An actual native CUSTOM packet, still subject to the owner's final judgement and durable act admission. */
    public record Decision(Offer offer, boolean agreed) { }

    public AgreementButtons(Server server, BooleanSupplier available, MindsChatPresentation style, Clock clock) {
        this.server = Objects.requireNonNull(server); this.available = Objects.requireNonNull(available);
        this.style = Objects.requireNonNull(style); this.clock = Objects.requireNonNull(clock);
    }

    /** Shows one private immutable offer. The supplied guard rechecks its original target and exact terms. */
    public boolean show(Offer offer, Predicate<Offer> stillCurrent, Consumer<Decision> answer) {
        Objects.requireNonNull(offer); Objects.requireNonNull(stillCurrent); Objects.requireNonNull(answer);
        if (!active()) { return false; }
        Instant now = clock.instant();
        if (!now.isBefore(offer.expiresAt()) || offer.expiresAt().isAfter(now.plus(MAX_LIFETIME))) { return false; }
        used.values().removeIf(expiry -> !now.isBefore(expiry));
        Pending previous = waiting.get(offer.target().playerId());
        if (used.containsKey(offer.id()) || waiting.values().stream().anyMatch(pending ->
                pending.offer.id().equals(offer.id()) && !pending.offer.equals(offer))) { return false; }
        Player player = server.getPlayer(offer.target().playerId());
        if (!eligible(player, offer.target().playerId()) || !current(stillCurrent, offer) || !active()) { return false; }
        waiting.values().removeIf(pending -> expired(pending, now));
        if (waiting.size() + used.size() >= MAX_PENDING) { return false; }
        String terms = terms(offer);
        if (terms.length() > 4096) { return false; } // Never truncate consent terms.
        Component line = style.critical(terms)
                .append(Component.text("[Agree]", style.criticalColor()).decoration(TextDecoration.BOLD, style.criticalBold())
                        .clickEvent(ClickEvent.custom(key(offer.id(), true))))
                .append(Component.text(" "))
                .append(Component.text("[Decline]", style.noticeColor()).clickEvent(ClickEvent.custom(key(offer.id(), false))));
        Pending pending = new Pending(offer, now, stillCurrent, answer);
        if (previous != null && !previous.offer.id().equals(offer.id())) {
            used.put(previous.offer.id(), previous.offer.expiresAt());
        }
        waiting.put(offer.target().playerId(), pending);
        try {
            player.sendMessage(line);
            return true;
        } catch (RuntimeException | LinkageError failedSend) {
            waiting.remove(offer.target().playerId(), pending);
            return false;
        }
    }

    private static String terms(Offer offer) {
        var ask = offer.ask();
        String resident = offer.target().residentName();
        if (ask.kind() == ResidentActionPort.Kind.TAKE && offer.information().isEmpty()
                && ask.residentGives().isEmpty() && !ask.playerGives().isEmpty()) {
            String gift = resident + " " + GiftRequestWords.items(ask.playerGives()) + " from your inventory";
            if (offer.acceptsGroundGift()) {
                return "Agree to give " + gift + ", or drop that amount near " + resident + " instead. ";
            }
            return "Give " + gift + "? ";
        }
        return resident + " " + ConversationActions.terms(ask)
                + offer.information().map(information -> " for what it knows of " + information.name()).orElse("")
                + ". Choose before this offer expires: ";
    }

    @EventHandler public void onCustomClick(PlayerCustomClickEvent event) {
        if (!active() || !(event.getCommonConnection() instanceof PlayerGameConnection connection)) { return; }
        click(connection.getPlayer(), event.getIdentifier());
    }

    /** Package-visible for transport controls; ordinary chat, commands and right-click have no entry here. */
    boolean click(Player player, Key identifier) {
        if (!active() || player == null || !NAMESPACE.equals(identifier.namespace())) { return false; }
        String value = identifier.value();
        if (!value.startsWith(PREFIX)) { return false; }
        String[] parts = value.substring(PREFIX.length()).split("/", -1);
        if (parts.length != 2 || !(parts[1].equals("agree") || parts[1].equals("decline"))) { return false; }
        UUID id;
        try {
            id = UUID.fromString(parts[0]);
            if (!id.toString().equals(parts[0])) { return false; }
        } catch (IllegalArgumentException malformed) { return false; }
        UUID playerId = player.getUniqueId();
        Pending pending = waiting.get(playerId);
        if (pending == null || !pending.offer.id().equals(id) || !eligible(player, pending.offer.target().playerId())) { return false; }
        if (expired(pending, clock.instant()) || !current(pending.current, pending.offer)) {
            waiting.remove(playerId, pending);
            used.put(pending.offer.id(), pending.offer.expiresAt());
            return false;
        }
        if (!active() || !waiting.remove(playerId, pending)) { return false; }
        used.put(pending.offer.id(), pending.offer.expiresAt());
        // Consume before owner dispatch. Failure or a lost reply cannot replay a monetary action.
        pending.answer.accept(new Decision(pending.offer, parts[1].equals("agree")));
        return true;
    }

    public void revoke(UUID playerId) {
        if (server.isPrimaryThread()) {
            Pending pending = waiting.remove(playerId);
            if (pending != null) { used.put(pending.offer.id(), pending.offer.expiresAt()); }
        }
    }

    private boolean active() {
        try { return !closed && server.isPrimaryThread() && available.getAsBoolean(); }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }
    private boolean eligible(Player player, UUID id) {
        return player != null && id.equals(player.getUniqueId()) && server.getPlayer(id) == player && player.isOnline()
                && !player.isDead() && player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION);
    }
    private static boolean current(Predicate<Offer> guard, Offer offer) {
        try { return guard.test(offer); } catch (RuntimeException | LinkageError unavailable) { return false; }
    }
    private static boolean expired(Pending pending, Instant now) {
        return now.isBefore(pending.issuedAt) || !now.isBefore(pending.offer.expiresAt());
    }
    static Key key(UUID id, boolean agree) { return Key.key(NAMESPACE, PREFIX + id + (agree ? "/agree" : "/decline")); }

    @Override public void close() {
        if (closed) { return; }
        closed = true; waiting.clear(); used.clear();
        org.bukkit.event.HandlerList.unregisterAll(this);
    }

    private record Pending(Offer offer, Instant issuedAt, Predicate<Offer> current, Consumer<Decision> answer) { }
}
