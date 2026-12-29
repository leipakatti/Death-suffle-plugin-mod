package fi.deathshuffle;

import java.util.*;
import java.util.function.Predicate;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;

public class DeathShuffle implements ModInitializer {
    private static final int ROUND_TICKS = 5 * 60 * 20;

    private record Task(String name, Predicate<DamageSource> matches) {}

    private static final class Contestant {
        final String name;
        Task task;
        boolean done;
        int totemDelay = -1;
        Contestant(String name) { this.name = name; }
    }

    private final Map<UUID, Contestant> players = new LinkedHashMap<>();
    private final Deque<Task> deck = new ArrayDeque<>();
    private boolean running;
    private int ticksLeft;
    private int nextRoundDelay = -1;

    private static Task msg(String name, String... ids) {
        return new Task(name, s -> Arrays.asList(ids).contains(s.getMsgId()));
    }

    private static String typeOf(Entity e) {
        return e == null ? "" : BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
    }

    private static Task mob(String name, String type) {
        return new Task(name, s -> typeOf(s.getEntity()).equals(type));
    }

    private static List<Task> allTasks() {
        return new ArrayList<>(List.of(
            msg("Kuole putoamalla", "fall"),
            msg("Kuole laavaan", "lava"),
            msg("Huku", "drown"),
            msg("Pala kuoliaaksi", "inFire", "onFire"),
            msg("Kuole kaktukseen", "cactus"),
            msg("Kuole marjapensaaseen", "sweetBerryBush"),
            msg("Jäädy kuoliaaksi puuterilumessa", "freeze"),
            msg("Jää putoavan alasimen alle", "anvil"),
            msg("Kuole magmalohkon päällä", "hotFloor"),
            msg("Tukehdu lohkon sisään", "inWall"),
            msg("Putoa tippukivipiikin päälle", "stalagmite"),
            new Task("Räjäytä itsesi TNT:llä", s -> typeOf(s.getDirectEntity()).equals("tnt")),
            mob("Anna creeperin räjäyttää sinut", "creeper"),
            mob("Kuole luurangon nuoleen", "skeleton"),
            mob("Anna zombin tappaa sinut", "zombie"),
            mob("Anna hämähäkin tappaa sinut", "spider"),
            mob("Kuole mehiläisen pistoon", "bee"),
            mob("Anna rautagolemin tappaa sinut", "iron_golem"),
            mob("Anna endermanin tappaa sinut", "enderman"),
            mob("Anna suden tappaa sinut", "wolf")
        ));
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) ->
            dispatcher.register(Commands.literal("ds")
                .then(Commands.literal("aloita").executes(c -> {
                    start(c.getSource().getServer());
                    return 1;
                }))
                .then(Commands.literal("lopeta").executes(c -> {
                    running = false;
                    broadcast(c.getSource().getServer(), "Peli lopetettu.");
                    return 1;
                }))));

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!running || !(entity instanceof ServerPlayer player)) return;
            Contestant c = players.get(player.getUUID());
            if (c == null || c.done || c.task == null || !c.task.matches().test(source)) return;
            c.done = true;
            c.totemDelay = 20;
        });

        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> running = false);
    }

    private void start(MinecraftServer server) {
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        if (online.size() < 2) {
            broadcast(server, "Tarvitaan vähintään 2 pelaajaa.");
            return;
        }
        players.clear();
        for (ServerPlayer p : online) {
            players.put(p.getUUID(), new Contestant(p.getName().getString()));
        }
        deck.clear();
        List<Task> tasks = allTasks();
        Collections.shuffle(tasks);
        deck.addAll(tasks);
        running = true;
        newRound(server);
    }

    private void newRound(MinecraftServer server) {
        nextRoundDelay = -1;
        if (deck.size() < players.size()) {
            running = false;
            broadcast(server, "Kaikki tehtävät käytetty. Tasapeli!");
            return;
        }
        ticksLeft = ROUND_TICKS;
        players.forEach((id, c) -> {
            c.task = deck.pop();
            c.done = false;
            c.totemDelay = -1;
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null) {
                title(p, c.task.name(), "Aikaa 5 minuuttia");
                p.sendSystemMessage(Component.literal("Tehtäväsi: " + c.task.name()));
            }
        });
    }

    private void tick(MinecraftServer server) {
        if (!running) return;

        players.forEach((id, c) -> {
            if (c.totemDelay < 0) return;
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p == null || !p.isAlive()) return; // odotetaan respawnia
            if (c.totemDelay-- == 0) {
                p.connection.send(new ClientboundEntityEventPacket(p, (byte) 35));
                title(p, "Tehty!", "Odota muita");
                broadcast(server, c.name + " suoritti tehtävänsä!");
            }
        });

        boolean allDone = players.values().stream().allMatch(c -> c.done);
        if (allDone) {
            boolean totemsShown = players.values().stream().allMatch(c -> c.totemDelay < 0);
            if (!totemsShown) return;
            if (nextRoundDelay < 0) nextRoundDelay = 100;
            if (--nextRoundDelay <= 0) newRound(server);
            return;
        }

        if (--ticksLeft <= 0) {
            finish(server);
            return;
        }

        if (ticksLeft % 20 == 0) {
            int s = ticksLeft / 20;
            String time = String.format("%d:%02d", s / 60, s % 60);
            players.forEach((id, c) -> {
                ServerPlayer p = server.getPlayerList().getPlayer(id);
                if (p == null) return;
                String text = c.done ? "Tehty! Odota muita" : c.task.name();
                p.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(text + " | " + time)));
            });
        }
    }

    private void finish(MinecraftServer server) {
        players.values().removeIf(c -> {
            if (!c.done) broadcast(server, c.name + " ei ehtinyt ja hävisi!");
            return !c.done;
        });
        if (players.size() > 1) {
            newRound(server);
            return;
        }
        running = false;
        String result = players.isEmpty() ? "Tasapeli!" : players.values().iterator().next().name + " voitti!";
        for (ServerPlayer p : server.getPlayerList().getPlayers()) title(p, result, "Peli ohi");
    }

    private static void title(ServerPlayer p, String title, String subtitle) {
        p.connection.send(new ClientboundSetTitlesAnimationPacket(10, 70, 20));
        p.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(subtitle)));
        p.connection.send(new ClientboundSetTitleTextPacket(Component.literal(title)));
    }

    private static void broadcast(MinecraftServer server, String text) {
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            p.sendSystemMessage(Component.literal(text));
        }
    }
}
