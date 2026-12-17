package com.mythicpowers.gui;

import com.mythicpowers.MythicPowers;
import com.mythicpowers.fx.Fx;
import com.mythicpowers.fx.Sounds;
import com.mythicpowers.power.Power;
import com.mythicpowers.power.Rarity;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The roll for a player whose game can't show the rolls in the world (1.42.0): Bedrock Edition and Java before 1.19.4
 * see MythicPowers' effects as particles (fx.ParticleView), and a reel of cards made of particles can't be read. So
 * theirs plays on the screen, like a slot machine: power names flash past in the middle of the screen in their
 * rarity's colours, with a tick for each, fast at first and slower and slower, a heartbeat near the end, and it stops
 * on their power (decided before it starts, like every roll). Then the normal reveal plays (Reveal.play). Sneaking
 * skips to the end (roll.skippable).
 *
 * 1.43.0, like the Reel of Fate: often the last name before it stops is a rarer power ("so close", with a heartbeat),
 * and before their power shows, its rarity climbs on the screen, Common, Rare, Epic... up to its own (the rarer, the
 * longer the climb), a chime higher each step.
 */
final class TitleRoll extends BukkitRunnable implements RollAnimation {

    /** How long the names flash past, and how long the result stays before the reveal, in ticks. */
    private static final int SPIN_TICKS = 100;
    private static final int HOLD_TICKS = 30;
    /** Ticks between two steps of the rarity climb. */
    private static final int CLIMB_STEP = 5;

    private final MythicPowers plugin;
    private final RollManager manager;
    private final Player player;
    private final Power result;

    /** The powers a name can show: like the Reel of Fate's cards (real chances, every rarity at least 4%). */
    private final List<Power> pool = new ArrayList<>();
    private final List<Double> weights = new ArrayList<>();
    private double total;

    private int tick;
    private int nextName;
    private Power shown;
    private boolean landed;
    private int landTick;
    /** A rarer power shown as the very last name before it stops (null = none this time). */
    private Power tease;
    /** The rarity climb: on while it runs, the rarity it is on, ticks since it started. */
    private boolean climbing;
    private int climbStep;
    private int climbTick;

    TitleRoll(MythicPowers plugin, RollManager manager, Player player, Power result) {
        this.plugin = plugin;
        this.manager = manager;
        this.player = player;
        this.result = result;
    }

    @Override
    public Player player() {
        return player;
    }

    /** Sneaking (roll.skippable): it stops on their power right away. */
    @Override
    public void skip() {
        if (!landed && !climbing && tick > 5) land();
    }

    @Override
    public void begin() {
        buildPool();
        tease = rarer();
        Sounds.playTo(player, Sound.ITEM_TRIDENT_RIPTIDE_1, 0.8f, 1.2f);
        Sounds.playTo(player, Sound.BLOCK_BEACON_POWER_SELECT, 0.7f, 1.4f);
        runTaskTimer(plugin, 1L, 1L);
    }

    @Override
    public void run() {
        if (!player.isOnline()) {
            stop();
            manager.finished(player);
            return;
        }
        tick++;
        if (climbing) {
            climbTick();
            return;
        }
        if (landed) {
            if (++landTick >= HOLD_TICKS) finish();
            return;
        }
        if (tick >= SPIN_TICKS) {
            startClimb();
            return;
        }
        double u = tick / (double) SPIN_TICKS;
        if (tick >= nextName) {
            // the names come slower and slower: every 2 ticks at first, every 10 at the end
            nextName = tick + 2 + (int) Math.round(8 * u * u);
            // so close: the very last name before it stops can be a rarer power
            boolean last = nextName >= SPIN_TICKS;
            shown = last && tease != null ? tease : randomPower(shown);
            show(shown);
            Sounds.playTo(player, Sound.BLOCK_NOTE_BLOCK_HAT, 0.55f, (float) (0.8 + u));
            if (last && tease != null) {
                Sounds.playTo(player, Sound.ENTITY_WARDEN_HEARTBEAT, 0.9f, 1.25f);
                Sounds.playTo(player, Sound.BLOCK_BELL_RESONATE, 0.5f, 1.4f);
            }
        }
        if (u > 0.72 && tick % 10 == 0) Sounds.playTo(player, Sound.ENTITY_WARDEN_HEARTBEAT, 0.7f, 0.9f + (float) u * 0.4f);
        if (tick % 2 == 0) {
            boolean skippable = plugin.getConfig().getBoolean("roll.skippable", true);
            player.sendActionBar(Component.text("✦ Rolling your power ✦", NamedTextColor.LIGHT_PURPLE)
                    .append(Component.text(skippable ? "   (sneak to skip)" : "", NamedTextColor.DARK_GRAY)));
        }
        // a ring of the shown power's colour turns at their feet
        if (tick % 4 == 0 && shown != null) {
            Fx.ring(player.getLocation().add(0, 0.1, 0), Fx.up(), 1.2, 14, tick * 0.2, shown.theme().primary(), 1.0f);
        }
    }

    /** One name in the middle of the screen, its rarity under it. */
    private void show(Power p) {
        player.showTitle(Title.title(
                Component.text("» " + p.displayName() + " «", p.rarity().color()).decoration(TextDecoration.BOLD, true),
                p.rarity().display(),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(1500), Duration.ZERO)));
    }

    /**
     * It stops: the rarity climbs first, Common, Rare, Epic... one step every CLIMB_STEP ticks with a chime a little
     * higher each time, up to the power's own rarity (none for Common), then the power itself (land).
     */
    private void startClimb() {
        if (result.rarity().ordinal() == 0) {
            land();
            return;
        }
        climbing = true;
        climbStep = 0;
        climbTick = 0;
        Sounds.playTo(player, Sound.BLOCK_ANVIL_LAND, 0.25f, 1.9f);
    }

    private void climbTick() {
        if (climbTick++ % CLIMB_STEP != 0) return;
        Rarity step = Rarity.values()[Math.min(climbStep, Rarity.values().length - 1)];
        if (step.ordinal() >= result.rarity().ordinal()) {
            climbing = false;
            land();
            return;
        }
        player.showTitle(Title.title(
                Component.text("★ " + step.label().toUpperCase(Locale.ROOT) + " ★", step.color()).decoration(TextDecoration.BOLD, true),
                Component.text("…", NamedTextColor.GRAY),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(800), Duration.ZERO)));
        float pitch = 0.6f + 0.18f * climbStep;
        Sounds.playTo(player, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, pitch);
        Sounds.playTo(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f, pitch);
        Fx.ring(player.getLocation().add(0, 0.1, 0), Fx.up(), 1.0 + 0.2 * climbStep, 16, climbStep * 0.5,
                org.bukkit.Color.fromRGB(step.color().value()), 1.1f);
        climbStep++;
    }

    /** A rarer power than theirs to show as the last name before it stops (55% of the time; never for VoidBorn). */
    private Power rarer() {
        if (result.rarity() == Rarity.SECRET || ThreadLocalRandom.current().nextDouble() >= 0.55) return null;
        List<Power> rarer = new ArrayList<>();
        for (Power p : pool) {
            if (p.rarity().ordinal() > result.rarity().ordinal()) rarer.add(p);
        }
        return rarer.isEmpty() ? null : rarer.get(ThreadLocalRandom.current().nextInt(rarer.size()));
    }

    /** It stops on their power: a clunk and a bell, and the name in the power's own colours. */
    private void land() {
        landed = true;
        landTick = 0;
        shown = result;
        player.showTitle(Title.title(
                Component.text("✦ " + result.displayName() + " ✦", result.theme().text()).decoration(TextDecoration.BOLD, true),
                result.rarity().display(),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(2500), Duration.ofMillis(300))));
        Sounds.playTo(player, Sound.BLOCK_ANVIL_LAND, 0.25f, 1.9f);
        Sounds.playTo(player, Sound.BLOCK_NOTE_BLOCK_BELL, 0.9f, 1.2f);
        if (result.rarity().ordinal() >= Rarity.LEGENDARY.ordinal()) Sounds.playTo(player, Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.8f, 1f);
        Fx.ring(player.getLocation().add(0, 0.1, 0), Fx.up(), 1.8, 24, 0, result.theme().accent(), 1.4f);
    }

    private void finish() {
        stop();
        cleanup();
        manager.finished(player);
        plugin.powers().setRolling(player, false);
        Reveal.play(plugin, player, result, true);
    }

    @Override
    public void stop() {
        try {
            cancel();
        } catch (IllegalStateException ignored) {
            // not scheduled
        }
    }

    /** Nothing was put in the world; the action bar is given back. */
    @Override
    public void cleanup() {
        if (player.isOnline()) player.sendActionBar(Component.empty());
    }

    // ------------------------------------------------------------------ the names

    private void buildPool() {
        int n = Rarity.values().length;
        double[] share = new double[n];
        int[] count = new int[n];
        for (Power p : Power.values()) {
            double c = plugin.powers().chance(p);
            if (c <= 0 && p != result) continue;
            share[p.rarity().ordinal()] += Math.max(0, c);
            count[p.rarity().ordinal()]++;
        }
        for (Power p : Power.values()) {
            if (plugin.powers().chance(p) <= 0 && p != result) continue;
            int o = p.rarity().ordinal();
            double w = Math.max(share[o], 0.04) / Math.max(1, count[o]);
            pool.add(p);
            weights.add(w);
            total += w;
        }
    }

    /** A random power to show (never the one shown just before, if it can help it). */
    private Power randomPower(Power not) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int tries = 0; tries < 8 && total > 0; tries++) {
            double x = rnd.nextDouble() * total;
            Power pick = pool.get(pool.size() - 1);
            for (int i = 0; i < pool.size(); i++) {
                x -= weights.get(i);
                if (x <= 0) {
                    pick = pool.get(i);
                    break;
                }
            }
            if (pick != not) return pick;
        }
        Power[] all = Power.values();
        return all[rnd.nextInt(all.length)];
    }
}
