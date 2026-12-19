package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Routes the player’s {@code /reply <resident>} and {@code /minds reply <resident>} to the same
 * conversation admission as {@link PaperTalkGestures}, and owns the remaining operator commands.
 *
 * <p>Operator subcommands need {@link PaperPlayerDialogue#ADMIN_PERMISSION}. {@code /minds usage
 * [player]} shows spend against the caps: the server's, the named or calling player's, and the
 * top spenders, as the supplied lines; the console may ask too. {@code /minds nature} shows the
 * drawn nature of the resident under the calling player's crosshair: the sentence its role text
 * carries and the levels that decide what it tells one player of another. Neither asks a model,
 * stores anything, or prints model text or a player's words.
 *
 * <p>{@code /minds village} is the operator's hand on a village's name, for the
 * village the calling player stands in: alone it says the name; {@code name <new name>} sets one
 * the operator typed, which must pass the same judgement as a name a model wrote
 * ({@link VillageNamePrompt#accepted}); and {@code rename} throws the name away, so that
 * {@link VillageNames} has a model write another, unlike the one thrown away, the next time
 * someone talks with one of the village's residents. It asks no model itself; the name is set
 * and cleared through {@link VillageNamePort}, and each change leaves one operator line,
 * {@code Village name: outcome=<set|cleared> code=operator village=<key> player=<uuid>}, ending
 * in {@code name=<the name>} when one was set.
 *
 * <p>{@code /minds strangers [blocks]} lists the residents within {@link ResidentStrangers#RADIUS_BLOCKS}
 * of the calling player, or within the reach given, nearest first, that keep no memory of that player
 * ({@link ResidentStrangers}), so that a scripted player's scenario talks with one that holds no
 * history of it. It asks no model and stores nothing; the replies come once storage has answered.
 * {@code /minds natures [blocks]} lists the same residents with their drawn natures in the words that decide
 * what each does with talk of others ({@link ResidentNatures}), so that a scenario chooses the
 * resident it needs by rule; it asks no model, reads no storage and names no player.
 *
 * <p>{@link #install} takes over the declared command's executor on the server thread and
 * {@link #close} restores each executor this owner installed.
 */
public final class MindsOperatorCommand implements CommandExecutor, AutoCloseable {
    private final JavaPlugin plugin;
    private final ai.epic.minds.runtime.chat.MindsChatPresentation chat;
    private final Server server;
    private final Function<Player, Optional<UUID>> aimedResident;
    private final Function<UUID, ApiResult<VillagerMindContext>> byEntity;
    private final Function<Optional<UUID>, List<String>> usageLines;
    private final double reachBlocks;
    private final Supplier<Optional<VillageNamePort>> villages;
    private final VillageNames names;
    private final ResidentStrangers strangers;
    private final StatedPriceProof priceProof;
    private PluginCommand command;
    private CommandExecutor previousExecutor;
    private NamedResidentReply reply;
    private PluginCommand replyCommand;
    private CommandExecutor previousReplyExecutor;
    private boolean closed;

    /**
     * @param aimedResident the resident body under a player's crosshair, when there is one
     * @param byEntity Villagers' current resident for a body's entity UUID
     * @param usageLines spend against the caps as plain lines, with a named player's own line when one is given
     * @param reachBlocks how near a resident must be to be aimed at, for the hint
     */
    public MindsOperatorCommand(JavaPlugin plugin, Function<Player, Optional<UUID>> aimedResident,
                                Function<UUID, ApiResult<VillagerMindContext>> byEntity,
                                Function<Optional<UUID>, List<String>> usageLines, double reachBlocks) {
        this(plugin, aimedResident, byEntity, usageLines, reachBlocks, Optional::empty, VillageNames.none());
    }

    /** A command whose {@code /minds strangers} finds nobody a stranger. */
    public MindsOperatorCommand(JavaPlugin plugin, Function<Player, Optional<UUID>> aimedResident,
                                Function<UUID, ApiResult<VillagerMindContext>> byEntity,
                                Function<Optional<UUID>, List<String>> usageLines, double reachBlocks,
                                Supplier<Optional<VillageNamePort>> villages, VillageNames names) {
        this(plugin, aimedResident, byEntity, usageLines, reachBlocks, villages, names, ResidentStrangers.none(),
                new StatedPriceProof(Optional::empty));
    }

    /**
     * @param villages the village owner's naming port, resolved at each use; empty leaves
     *     {@code /minds village} with nothing to describe
     * @param names the owner that has villages named, told when an operator throws a name away
     * @param strangers the owner that finds residents who have never met a player
     */
    public MindsOperatorCommand(JavaPlugin plugin, Function<Player, Optional<UUID>> aimedResident,
                                Function<UUID, ApiResult<VillagerMindContext>> byEntity,
                                Function<Optional<UUID>, List<String>> usageLines, double reachBlocks,
                                Supplier<Optional<VillageNamePort>> villages, VillageNames names,
                                ResidentStrangers strangers, StatedPriceProof priceProof) {
        this.strangers = Objects.requireNonNull(strangers, "strangers");
        this.priceProof = Objects.requireNonNull(priceProof, "priceProof");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.chat = ai.epic.minds.runtime.chat.MindsChatPresentation.from(plugin.getConfig());
        this.server = plugin.getServer();
        this.aimedResident = Objects.requireNonNull(aimedResident, "aimedResident");
        this.byEntity = Objects.requireNonNull(byEntity, "byEntity");
        this.usageLines = Objects.requireNonNull(usageLines, "usageLines");
        this.reachBlocks = reachBlocks;
        this.villages = Objects.requireNonNull(villages, "villages");
        this.names = Objects.requireNonNull(names, "names");
    }

    /** Installs once on the server thread. */
    public void install() {
        requireServerThread();
        if (closed || command != null) {
            throw new IllegalStateException("The minds command is already installed or closed.");
        }
        PluginCommand declared = Objects.requireNonNull(plugin.getCommand("minds"), "Declared minds command");
        command = declared;
        previousExecutor = declared.getExecutor();
        declared.setExecutor(this);
    }

    /** Installs both spellings of an explicit named dialogue opener alongside the operator commands. */
    public void install(PlayerDialoguePort port, PlayerDialogueService dialogue) {
        install();
        reply = new NamedResidentReply(reachBlocks, port, dialogue);
        replyCommand = Objects.requireNonNull(plugin.getCommand("reply"), "Declared resident reply command");
        previousReplyExecutor = replyCommand.getExecutor();
        replyCommand.setExecutor(this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command used, String label, String[] arguments) {
        if (closed || !server.isPrimaryThread()) {
            return true;
        }
        if (reply != null && (used == replyCommand || (arguments.length > 0 && arguments[0].equalsIgnoreCase("reply")))) {
            if (sender instanceof Player player) {
                String[] name = used == replyCommand ? arguments : Arrays.copyOfRange(arguments, 1, arguments.length);
                reply.open(player, String.join(" ", name)).ifPresent(line -> status(player, line));
            } else {
                sender.sendMessage(output(sender, "This command requires a player."));
            }
        } else if (arguments.length >= 1 && arguments[0].equalsIgnoreCase("activity")) {
            activity(sender, arguments);
        } else if (arguments.length >= 1 && arguments[0].equalsIgnoreCase("priceproof")) {
            priceProof(sender, arguments);
        } else if (arguments.length >= 1 && arguments[0].equalsIgnoreCase("usage")) {
            usage(sender, arguments);
        } else if (arguments.length == 1 && arguments[0].equalsIgnoreCase("nature")) {
            if (sender instanceof Player player) {
                nature(player);
            } else {
                sender.sendMessage(output(sender, "[EpicAI-Minds] This command requires a player."));
            }
        } else if ((arguments.length == 1 || arguments.length == 2) && arguments[0].equalsIgnoreCase("natures")) {
            if (sender instanceof Player player) {
                natures(player, arguments.length == 2 ? arguments[1] : null);
            } else {
                sender.sendMessage(output(sender, "[EpicAI-Minds] This command requires a player."));
            }
        } else if ((arguments.length == 1 || arguments.length == 2) && arguments[0].equalsIgnoreCase("strangers")) {
            if (sender instanceof Player player) {
                strangers(player, arguments.length == 2 ? arguments[1] : null);
            } else {
                sender.sendMessage(output(sender, "[EpicAI-Minds] This command requires a player."));
            }
        } else if (arguments.length >= 1 && arguments[0].equalsIgnoreCase("village")) {
            if (sender instanceof Player player) {
                village(player, arguments);
            } else {
                sender.sendMessage(output(sender, "[EpicAI-Minds] This command requires a player."));
            }
        } else {
            sender.sendMessage(output(sender, "[EpicAI-Minds] To talk with a resident, right-click or use /reply <resident name>, then speak in "
                    + "chat. Operators: /minds usage [player], /minds nature, /minds natures [blocks], "
                    + "/minds strangers [blocks], "
                    + "/minds village [name <new name> | rename]."));
        }
        return true;
    }

    /** The ordinary captured own-body activity only; no provider, binding, task or write. */
    private void activity(CommandSender sender, String[] arguments) {
        if (!sender.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] This command needs operator permission."));
            return;
        }
        if (arguments.length != 2) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] Usage: /minds activity <actor UUID>"));
            return;
        }
        try {
            UUID actor = UUID.fromString(arguments[1]);
            var minds = server.getServicesManager().load(ai.epic.minds.runtime.ActorMindService.class);
            var body = minds == null ? Optional.<com.google.gson.JsonObject>empty() : minds.detached().observedNow(actor);
            var captured = body.map(value -> value.get("activity"))
                    .filter(com.google.gson.JsonElement::isJsonObject).map(com.google.gson.JsonElement::getAsJsonObject);
            if (captured.isEmpty()) {
                sender.sendMessage(output(sender, "[EpicAI-Minds] Activity: UNKNOWN"));
                return;
            }
            StringBuilder line = new StringBuilder("[EpicAI-Minds] Activity:");
            for (String field : List.of("craft_in_progress", "entity_interaction_in_progress",
                    "exchange_in_progress", "portal_travel_in_progress", "idle")) {
                var value = captured.orElseThrow().get(field);
                if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
                    sender.sendMessage(output(sender, "[EpicAI-Minds] Activity: UNKNOWN"));
                    return;
                }
                line.append(' ').append(field).append('=').append(value.getAsBoolean());
            }
            var trip = captured.orElseThrow().getAsJsonObject("vehicle_trip");
            if (trip != null) {
                var phase = trip.get("phase");
                var kind = trip.get("kind");
                line.append(" vehicle_trip_phase=").append(phase != null && phase.isJsonPrimitive()
                        && phase.getAsJsonPrimitive().isString() ? phase.getAsString() : "UNKNOWN");
                if (kind != null && kind.isJsonPrimitive() && kind.getAsJsonPrimitive().isString()) {
                    line.append(" vehicle_trip_kind=").append(kind.getAsString());
                }
            }
            sender.sendMessage(output(sender, line.toString()));
        } catch (IllegalArgumentException invalid) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] Activity: invalid_actor"));
        } catch (RuntimeException | LinkageError unavailable) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] Activity: UNKNOWN"));
        }
    }

    private void priceProof(CommandSender sender, String[] arguments) {
        if (!sender.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] This command needs operator permission."));
            return;
        }
        if (arguments.length != 4 && (arguments.length != 5 || !arguments[4].equalsIgnoreCase("each"))) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] Usage: /minds priceproof <actor UUID> <online buyer UUID> <item_key> [each]"));
            return;
        }
        try {
            UUID actor = UUID.fromString(arguments[1]);
            UUID buyer = UUID.fromString(arguments[2]);
            Player online = server.getPlayer(buyer);
            if (online == null || !online.isOnline()) {
                sender.sendMessage(output(sender, "[EpicAI-Minds] Price proof result=BLOCKED code=buyer_not_online"));
                return;
            }
            priceProof.inspect(actor, buyer, arguments[3], arguments.length == 5).forEach(line ->
                    sender.sendMessage(output(sender, "[EpicAI-Minds] " + line)));
        } catch (IllegalArgumentException failure) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] Price proof result=BLOCKED code=invalid_uuid"));
        }
    }

    /** Shows, sets or throws away the name of the village an operator stands in. */
    private void village(Player player, String[] arguments) {
        if (!player.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            status(player, "You do not have permission to name a village.");
            return;
        }
        try {
            Location at = player.getLocation();
            Optional<VillageNamePort> port = Objects.requireNonNull(villages.get(), "villages");
            Optional<VillageNamePort.Standing> found = port.flatMap(owner ->
                    owner.villageAt(at.getWorld().getUID(), at.getX(), at.getY(), at.getZ()));
            if (found.isEmpty()) {
                status(player, "You are not standing in a village that can be named just now.");
                return;
            }
            VillageNamePort.Standing village = found.orElseThrow();
            if (arguments.length == 1) {
                status(player, village.name().map(name -> "This village is called " + name + ".")
                        .orElse("This village has no name yet. It is given one when someone talks with one of its residents."));
            } else if (arguments.length == 2 && arguments[1].equalsIgnoreCase("rename")) {
                if (village.name().isEmpty()) {
                    status(player, "This village has no name to throw away.");
                } else if (!port.orElseThrow().rename(village.villageKey(), Optional.empty())) {
                    status(player, "The village's name could not be changed just now.");
                } else {
                    names.forget(village.villageKey(), village.name());
                    report("cleared", village.villageKey(), player, "");
                    status(player, village.name().orElseThrow() + " is forgotten. This village is given a new name the "
                            + "next time someone talks with one of its residents.");
                }
            } else if (arguments.length >= 3 && arguments[1].equalsIgnoreCase("name")) {
                Optional<String> name = VillageNamePrompt.accepted(
                        ai.epic.minds.runtime.text.PlayerText.filtered(String.join(" ", Arrays.copyOfRange(arguments, 2, arguments.length))),
                        village.namesTaken());
                if (name.isEmpty()) {
                    status(player, "That is not a name a village can carry: letters only, with single spaces, hyphens "
                            + "or apostrophes, a capital to begin it, at most three words and 32 characters, and unlike "
                            + "every other village's.");
                } else if (!port.orElseThrow().rename(village.villageKey(), name)) {
                    status(player, "The village's name could not be changed just now.");
                } else {
                    names.forget(village.villageKey(), Optional.empty());
                    report("set", village.villageKey(), player, " name=" + name.orElseThrow());
                    status(player, "This village is now called " + name.orElseThrow() + ".");
                }
            } else {
                status(player, "Use /minds village, /minds village name <new name> or /minds village rename.");
            }
        } catch (RuntimeException | LinkageError failure) {
            status(player, "The village's name is unavailable just now.");
        }
    }

    private void report(String outcome, String villageKey, Player player, String detail) {
        plugin.getLogger().info("Village name: outcome=" + outcome + " code=operator village=" + villageKey + " player="
                + player.getUniqueId() + detail);
    }

    /** Shows an operator the drawn nature of the resident under their crosshair. */
    private void nature(Player player) {
        if (!player.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            status(player, "You do not have permission to view a resident's nature.");
            return;
        }
        try {
            Optional<UUID> target = aimedResident.apply(player);
            ApiResult<VillagerMindContext> found = target.isEmpty() ? null : byEntity.apply(target.orElseThrow());
            if (found == null || !found.succeeded()) {
                status(player, "Aim at a resident within " + (int) Math.floor(reachBlocks)
                        + " blocks before using /minds nature.");
                return;
            }
            VillagerMindContext resident = found.value().orElseThrow();
            PersonaTraits traits = PersonaTraits.of(resident.characterId());
            status(player, resident.displayName() + ", " + resident.professionLabel() + ". " + traits.nature());
            status(player, "Gossip " + level(traits.level(PersonaTraits.Trait.GOSSIP)) + ", discretion "
                    + level(traits.level(PersonaTraits.Trait.DISCRETION)) + ", generosity "
                    + level(traits.generosity()) + ", courage " + level(traits.level(PersonaTraits.Trait.COURAGE)) + ".");
        } catch (RuntimeException | LinkageError failure) {
            status(player, "That resident's nature is unavailable just now.");
        }
    }

    /** Lists the residents near an operator that have never met them, nearest first. */
    private void strangers(Player player, String blocks) {
        if (!player.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            status(player, "You do not have permission to list residents.");
            return;
        }
        Optional<List<ResidentStrangers.Candidate>> found = nearby(player, blocks);
        if (found.isEmpty()) {
            return;
        }
        UUID playerId = player.getUniqueId();
        strangers.list(playerId, found.orElseThrow(), line -> {
            Player online = server.getPlayer(playerId);
            if (online != null) {
                status(online, line);
            }
        });
    }

    /** Lists the drawn nature of each resident near an operator, nearest first ({@link ResidentNatures}). */
    private void natures(Player player, String blocks) {
        if (!player.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            status(player, "You do not have permission to list residents.");
            return;
        }
        nearby(player, blocks).ifPresent(found -> ResidentNatures.lines(found).forEach(line -> status(player, line)));
    }

    /** The widest reach an operator may ask a listing for, in blocks. */
    static final int MAX_LISTING_BLOCKS = 160;

    /**
     * The residents within {@code blocks} of the player ({@link ResidentStrangers#RADIUS_BLOCKS}
     * when none is given; a whole number from 8 to {@link #MAX_LISTING_BLOCKS}), nearest first;
     * empty, with the player told so, when they cannot be read or the reach is not such a number. A
     * scripted player standing at the edge of a village asks a wider reach (on 2026-11-15 one 72
     * blocks from the only resident it needed missed her at the default).
     */
    private Optional<List<ResidentStrangers.Candidate>> nearby(Player player, String blocks) {
        double radius = ResidentStrangers.RADIUS_BLOCKS;
        if (blocks != null) {
            try {
                radius = Integer.parseInt(blocks);
            } catch (NumberFormatException notANumber) {
                radius = -1;
            }
            if (radius < 8 || radius > MAX_LISTING_BLOCKS) {
                status(player, "Give the reach as a whole number of blocks from 8 to " + MAX_LISTING_BLOCKS + ".");
                return Optional.empty();
            }
        }
        List<ResidentStrangers.Candidate> found = new java.util.ArrayList<>();
        try {
            List<org.bukkit.entity.Entity> bodies = player.getNearbyEntities(radius, radius, radius).stream()
                    .filter(org.bukkit.entity.Mannequin.class::isInstance)
                    .sorted(java.util.Comparator.comparingDouble((org.bukkit.entity.Entity body) ->
                            body.getLocation().distanceSquared(player.getLocation()))).toList();
            for (org.bukkit.entity.Entity body : bodies) {
                ApiResult<VillagerMindContext> resident = byEntity.apply(body.getUniqueId());
                if (resident != null && resident.succeeded()) {
                    found.add(new ResidentStrangers.Candidate(body.getUniqueId(), resident.value().orElseThrow()));
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            status(player, "Residents cannot be read just now.");
            return Optional.empty();
        }
        return Optional.of(found);
    }

    private static String level(PersonaTraits.Level level) {
        return level.name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    /** Shows spend against the caps: the server's, the named or calling player's, and the top spenders. */
    private void usage(CommandSender sender, String[] arguments) {
        if (!sender.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] You do not have permission to view model usage."));
            return;
        }
        Optional<UUID> subject = sender instanceof Player self ? Optional.of(self.getUniqueId()) : Optional.empty();
        if (arguments.length >= 2) {
            Player named = server.getPlayerExact(arguments[1]);
            if (named == null) {
                sender.sendMessage(output(sender, "[EpicAI-Minds] That player is not online."));
                return;
            }
            subject = Optional.of(named.getUniqueId());
        }
        List<String> lines;
        try {
            lines = usageLines.apply(subject);
        } catch (RuntimeException failure) {
            lines = List.of();
        }
        if (lines.isEmpty()) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] No model usage is recorded."));
            return;
        }
        for (String line : lines) {
            sender.sendMessage(output(sender, "[EpicAI-Minds] " + line));
        }
    }

    /** Gives the command back to whoever had it; idempotent, server thread. */
    @Override
    public void close() {
        requireServerThread();
        if (closed) {
            return;
        }
        closed = true;
        if (replyCommand != null && replyCommand.getExecutor() == this) {
            replyCommand.setExecutor(previousReplyExecutor);
        }
        if (command != null && command.getExecutor() == this) {
            command.setExecutor(previousExecutor);
        }
    }

    private void requireServerThread() {
        if (!server.isPrimaryThread()) {
            throw new IllegalStateException("The minds command is installed and closed on the server thread.");
        }
    }

    private void status(Player player, String text) {
        player.sendMessage(chat.notice(text));
    }
    /** Player presentation only; console/operator protocol text and logs remain literal. */
    private Component output(CommandSender sender, String text) {
        if (!(sender instanceof Player)) { return Component.text(text); }
        String prefix = "[EpicAI-Minds] ";
        return chat.notice(text.startsWith(prefix) ? text.substring(prefix.length()) : text);
    }

}
