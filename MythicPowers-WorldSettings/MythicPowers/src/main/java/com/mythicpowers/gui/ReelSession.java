package com.mythicpowers.gui;

import com.mythicpowers.MythicPowers;
import com.mythicpowers.fx.Sounds;
import com.mythicpowers.fx.Displays;
import com.mythicpowers.fx.Fx;
import com.mythicpowers.power.AbilitySpec;
import com.mythicpowers.power.Heads;
import com.mythicpowers.power.Power;
import com.mythicpowers.power.Rarity;
import com.mythicpowers.power.Theme;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.WeatherType;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The Reel of Fate: how a power is rolled (roll.style: reel, the default since 1.36.0; 1.43.0 made it a slot machine
 * the player plays). It plays in the world in front of the player, in five steps:
 *
 *  1. OPEN   - a dark window opens with a golden marker in the middle and marquee bulbs all around it, and a reel of
 *              power cards pops in: every card is a power's icon on a back in its rarity's colour (grey Common, blue
 *              Rare, purple Epic, gold Legendary, red Mythic, violet VoidBorn). The reel is made with the real chances,
 *              so most cards are Common and VoidBorn hardly ever flies past (every rarity shows up now and then).
 *  2. READY  - a golden lever stands beside the window: a click pulls it (or it pulls itself after a few seconds;
 *              roll.interactive: false skips this step).
 *  3. SPIN   - the reel shoots off and races past the marker, the bulbs chasing it, until the player clicks to stop it
 *              (or after a few seconds by itself). Then the brake: it slows down, ticking every time a card crosses the
 *              marker, higher and higher. In the last stretch a heartbeat and a drumroll join in, the bulbs take the
 *              colour of the card under the marker, its name shows, and every Epic-or-better card that crawls past
 *              rings out. It stops on a card, often with a rarer power right after it ("so close").
 *  4. SETTLE - with a rarer power right after it, the reel first creeps toward that one, almost ticks over... and falls
 *              back. Then it slides the card into the middle with a clunk, and the card powers up through the
 *              rarities, grey to blue to purple and on, until it reaches its own (the rarer, the longer the climb),
 *              with a fanfare and its real odds ("✔ LEGENDARY · 1 in 13").
 *  5. REVEAL - every other card drops out of the reel, the power grows in the middle under its rarity, its name flies
 *              together letter by letter under it and a shine runs across it, confetti of light rains down and
 *              fireworks of light go off (more for rarer ones, roll.fireworks), from Legendary up a golden shower, a
 *              pillar of light and the player's own sky turns dark (roll.dramatic-sky), VoidBorn shatters the window,
 *              its 3 abilities circle it and sink into it, then it flies into the player: Reveal (title, chat card,
 *              announcement).
 *
 * The power was decided (and saved) before any of this starts (RollManager.start). Where the reel stops is picked the
 * moment the brake comes down, as far ahead as the reel can still slow down in, so the click only decides when it
 * stops, never what it lands on, and nobody can tell early. Sneaking skips to the reveal (roll.skippable). The window
 * faces open space and gets narrower in tight spaces and lower under low ceilings. Every part is a display entity, so
 * nothing can hurt anyone.
 */
final class ReelSession extends BukkitRunnable implements RollAnimation {

    private enum Phase { OPEN, READY, SPIN, SETTLE, REVEAL }

    /** One card on the reel: the power's icon in front of a back in its rarity's colour. */
    private static final class Card {
        final Power power;
        final ItemDisplay icon;
        final TextDisplay back;
        /** Until this age the card is still popping in, so the reel leaves its size alone. */
        final int readyAt;
        double lastX = Double.NaN;

        Card(Power power, ItemDisplay icon, TextDisplay back, int readyAt) {
            this.power = power;
            this.icon = icon;
            this.back = back;
            this.readyAt = readyAt;
        }
    }

    private static final double TAU = Math.PI * 2;
    /** How far in front of the player the reel stands, at most (closer when a wall is in the way). */
    private static final double MAX_DISTANCE = 4.6;
    /** Ticks for the window to open and the cards to pop in. */
    private static final int OPEN_TICKS = 26;
    /** Once the reel has stopped: a breath, then it slides the card into the middle. */
    private static final int HOLD_TICKS = 7;
    private static final int SLIDE_TICKS = 9;
    /** How big an icon is at the middle of the reel (they get smaller toward the ends). */
    private static final float ICON = 0.95f;
    private static final Color BRAND = Color.fromRGB(0xB98CFF);
    private static final Color GOLD = Color.fromRGB(0xFFD54A);
    private static final Color PANEL = Color.fromRGB(0x0B0714);
    /** How many fireworks of light go off when the power is revealed (Common to VoidBorn). */
    private static final int[] FIREWORKS = {1, 2, 3, 5, 7, 10};
    /** Pieces of confetti of light that rain down when the power is revealed (Common to VoidBorn). */
    private static final int[] CONFETTI = {14, 18, 22, 28, 34, 40};
    /** The lever waits this long for a click, then pulls itself (roll.interactive). */
    private static final int READY_TICKS = 60;
    /** Cards per tick at full speed, and the ticks it takes to get there after the lever is pulled. */
    private static final double TOP_SPEED = 1.05;
    private static final int SPEED_UP_TICKS = 8;
    /** A click stops the reel once it has raced this long, and it stops by itself after FREE_MAX (FREE_AUTO without clicks). */
    private static final int FREE_MIN = 12;
    private static final int FREE_MAX = 80;
    private static final int FREE_AUTO = 18;
    /** The near miss: ticks the reel creeps toward the rarer card after its own, then holds there. */
    private static final int CREEP_TICKS = 11;
    private static final int TEASE_HOLD = 7;
    /** Ticks between two steps of the rarity climb once the card is in the middle. */
    private static final int CLIMB_STEP = 4;
    private static final Color LEVER_KNOB = Color.fromRGB(0xFF3B3B);
    /** The steps of the major scale in semitones (see note), and the notes of a fanfare (do mi sol do mi sol do). */
    private static final int[] MAJOR = {0, 2, 4, 5, 7, 9, 11};
    private static final int[] ARPEGGIO = {0, 2, 4, 7, 9, 11, 14};
    /** Light in each rarity's colour, for sparks, bursts and shockwaves (they take a Theme). */
    private static final Theme[] TIER_THEMES = new Theme[Rarity.values().length];

    static {
        for (Rarity r : Rarity.values()) {
            int rgb = r.color().value();
            TIER_THEMES[r.ordinal()] = Theme.of(rgb, mix(rgb, 0x000000, 0.45), mix(rgb, 0xFFFFFF, 0.55),
                    Material.GLASS, Material.GLASS, "✦✧", Sound.BLOCK_AMETHYST_BLOCK_CHIME, Sound.BLOCK_AMETHYST_BLOCK_CHIME);
        }
    }

    private final MythicPowers plugin;
    private final RollManager manager;
    private final Player player;
    private final Power result;
    /** True on a player's very first power (no power before): a welcome instead of "fate rewritten". */
    private final boolean firstRoll;
    private final Displays dsp;
    private final boolean skippable;
    private final boolean sky;
    private final boolean glow;
    /** roll.fireworks: fireworks of light (and confetti) when the power is revealed. */
    private final boolean fireworks;
    /** roll.interactive: the player pulls the lever and stops the reel with a click (1.43.0). */
    private final boolean interactive;

    /** Everything this roll put in the world, so it can always be cleaned up. */
    private final List<Display> scene = new ArrayList<>();

    private Location base;
    private Vector ahead;
    private Vector toPlayer;
    private Vector side;
    /** The middle of the window, where the marker is. */
    private Location center;
    /** Free space in front of the player, found while picking the way they face. */
    private double open = 7.5;
    /** Free height above the scene, and free space behind it (fireworks stay inside both). */
    private double ceiling = 6.5;
    private double behind = 2.0;
    /** Blocks between two cards, how much smaller everything is in a tight space (1 = full size), half the window. */
    private double spacing = 0.92;
    private double zoom = 1.0;
    private double halfWidth = 3.3;
    /** How many cards fit on each side of the marker. */
    private double visibleSlots = 3.6;
    private float cardW = 0.74f;
    private float cardH = 0.96f;
    private BossBar bar;

    private Phase phase = Phase.OPEN;
    /** Ticks in the current phase, and since the start. */
    private int tick;
    private int age;
    /** Until this age the action bar shows something that matters (no "sneak to skip" over it). */
    private int quietUntil;
    private boolean done;
    private boolean skipped;
    private boolean skyChanged;

    // ---------------------------------------------------------------- the reel
    /**
     * Every card on the reel, in order. The one at index winner is the rolled power: it is put there when the brake
     * comes down (until then winner is -1), far enough ahead that it isn't in the window yet.
     */
    private final List<Power> strip = new ArrayList<>();
    /** The powers a card can show, and how likely each one is (its real chance, every rarity at least 4%). */
    private final List<Power> cardPool = new ArrayList<>();
    private final List<Double> cardWeight = new ArrayList<>();
    private double cardTotal;
    private int winner = -1;
    /** True if a rarer power sits right after the winning card (the reel then stops close to it and creeps toward it). */
    private boolean teaseAfter;
    /** Where the reel is: the card index under the marker (between two cards when it isn't an integer). */
    private double pos;
    private double startPos;
    private double endPos;
    private double slideFrom;
    private int lastUnder = Integer.MIN_VALUE;
    private int lastClick = -10;
    private boolean plateBlank = true;
    /** Cards per tick right now, while it races (before the brake). */
    private double speed;
    /** The brake is down: from brakeFrom the reel slows to endPos in brakeTicks, starting at spin tick brakeStart. */
    private boolean braking;
    private double brakeFrom;
    private int brakeTicks = 1;
    private int brakeStart;
    /** The rarest card that has crawled past the marker while it slowed (it rings out when a rarer one does). */
    private int bestSeen = -1;
    /** How long the rarity climb takes once the card is in the middle, and the settle tick the reveal starts at. */
    private int climbTicks;
    private int revealAt = Integer.MAX_VALUE;

    // ---------------------------------------------------------------- the machine
    /** The lever beside the window (roll.interactive): its shaft, its knob and hub, where it turns, and how long it is. */
    private TextDisplay leverShaft;
    private TextDisplay leverKnob;
    private TextDisplay leverHub;
    private Location leverPivot;
    private float leverLength;
    /** The marquee bulbs around the window: the top row left to right, then the bottom row right to left. */
    private final List<TextDisplay> bulbs = new ArrayList<>();
    private int bulbStep = Integer.MIN_VALUE;
    private Color bulbColor = GOLD;
    /** The cards in the window right now, by their index on the reel. */
    private final Map<Integer, Card> shown = new HashMap<>();

    private TextDisplay panel;
    private TextDisplay frameTop;
    private TextDisplay frameBottom;
    private TextDisplay marker;
    private TextDisplay arrowTop;
    private TextDisplay arrowBottom;
    private TextDisplay plate;
    private TextDisplay banner;

    // ---------------------------------------------------------------- the reveal
    /** The rolled power's icon once the reel has stopped. */
    private ItemDisplay hero;
    private final List<TextDisplay> names = new ArrayList<>();
    /** The power's name under it, one letter each (they fly together when it is revealed), and each one's text. */
    private final List<TextDisplay> letters = new ArrayList<>();
    private final List<Component> letterText = new ArrayList<>();
    private boolean[] absorbed = new boolean[0];
    private int shots;

    ReelSession(MythicPowers plugin, RollManager manager, Player player, Power result, boolean firstRoll) {
        this.plugin = plugin;
        this.manager = manager;
        this.player = player;
        this.result = result;
        this.firstRoll = firstRoll;
        this.dsp = plugin.displays();
        this.skippable = plugin.getConfig().getBoolean("roll.skippable", true);
        this.sky = plugin.getConfig().getBoolean("roll.dramatic-sky", true);
        this.glow = plugin.getConfig().getBoolean("vfx.glow-outlines", true);
        this.fireworks = plugin.getConfig().getBoolean("roll.fireworks", true);
        this.interactive = plugin.getConfig().getBoolean("roll.interactive", true);
    }

    @Override
    public Player player() { return player; }

    // =====================================================================================
    //                                       SETUP
    // =====================================================================================

    @Override
    public void begin() {
        float yaw = bestYaw();
        Location stand = player.getLocation();
        stand.setYaw(yaw);
        stand.setPitch(2f);
        player.teleport(stand);

        double rad = Math.toRadians(yaw);
        ahead = new Vector(-Math.sin(rad), 0, Math.cos(rad));
        toPlayer = ahead.clone().multiply(-1);
        side = new Vector(-ahead.getZ(), 0, ahead.getX());
        double distance = clamp(open - 1.2, 2.8, MAX_DISTANCE);
        behind = Math.max(0.3, open - distance - 0.3);
        base = stand.clone().add(ahead.clone().multiply(distance));
        base.setYaw(0f);
        base.setPitch(0f);
        ceiling = headroom(base);

        // closer = narrower, so the whole reel always fits in view; under a low ceiling it hangs lower
        spacing = clamp(distance * 0.2, 0.62, 0.92);
        zoom = spacing / 0.92;
        halfWidth = spacing * 3.6;
        visibleSlots = halfWidth / spacing;
        cardW = (float) (0.74 * zoom);
        cardH = (float) (0.96 * zoom);
        double centerY = clamp(ceiling - 0.9, 1.05, 1.7);
        center = base.clone().add(0, centerY, 0);

        buildPool();
        buildStrip();

        bar = BossBar.bossBar(Component.text("✦ The Reel of Fate ✦", TextColor.color(0xE0C3FF)).decoration(TextDecoration.BOLD, true),
                0f, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS);
        player.showBossBar(bar);
        player.showTitle(Title.title(
                Component.text(firstRoll ? "✦ THE REEL OF FATE ✦" : "⟲ FATE REWRITTEN ⟳",
                        TextColor.color(firstRoll ? 0xE0C3FF : 0xFF7A7A)).decoration(TextDecoration.BOLD, true),
                Component.text(firstRoll ? "Every soul carries one power. Let's spin for yours." : "The reel spins again...",
                        NamedTextColor.GRAY),
                Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(1000), Duration.ofMillis(300))));

        sound(Sound.BLOCK_BEACON_ACTIVATE, 0.9f, 1.0f);
        sound(Sound.BLOCK_END_PORTAL_FRAME_FILL, 0.8f, 0.8f);
        buildFrame();
        buildBulbs();
        runTaskTimer(plugin, 1L, 1L);
    }

    /** Faces the player toward open space, so the reel isn't stuck inside a wall. */
    private float bestYaw() {
        float baseYaw = player.getLocation().getYaw();
        Location eye = player.getEyeLocation();
        float best = baseYaw;
        double bestDist = -1;
        for (int i = 0; i < 8; i++) {
            float offset = ((i + 1) / 2) * 45f * (i % 2 == 1 ? 1 : -1);
            float yaw = baseYaw + offset;
            double rad = Math.toRadians(yaw);
            Vector dir = new Vector(-Math.sin(rad), 0, Math.cos(rad));
            double d = Math.min(clearance(eye, dir), clearance(eye.clone().add(0, -1.0, 0), dir));
            if (d >= 7.0) {
                open = d;
                return yaw;
            }
            if (d > bestDist) {
                bestDist = d;
                best = yaw;
            }
        }
        open = Math.max(0, bestDist);
        return best;
    }

    private static double clearance(Location from, Vector dir) {
        RayTraceResult r = from.getWorld().rayTraceBlocks(from, dir, 7.5, FluidCollisionMode.NEVER, true);
        return r == null ? 7.5 : r.getHitPosition().distance(from.toVector());
    }

    /** Free height above the scene's ground, looking up from head height (at most 6.5 blocks). */
    private static double headroom(Location ground) {
        Location from = ground.clone().add(0, 1.0, 0);
        RayTraceResult r = from.getWorld().rayTraceBlocks(from, new Vector(0, 1, 0), 5.5, FluidCollisionMode.NEVER, true);
        return r == null ? 6.5 : 1.0 + r.getHitPosition().distance(from.toVector());
    }

    /**
     * The powers a card can show: every one that can be rolled (and the rolled one), each as likely as its real chance,
     * except that every rarity shows up at least 4% of the time, split between its powers.
     */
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
            cardPool.add(p);
            cardWeight.add(w);
            cardTotal += w;
        }
    }

    /** A random card (never the power in not, if it can help it). */
    private Power randomCard(ThreadLocalRandom rnd, Power not) {
        for (int tries = 0; tries < 8 && cardTotal > 0; tries++) {
            double x = rnd.nextDouble() * cardTotal;
            Power pick = cardPool.get(cardPool.size() - 1);
            for (int i = 0; i < cardPool.size(); i++) {
                x -= cardWeight.get(i);
                if (x <= 0) {
                    pick = cardPool.get(i);
                    break;
                }
            }
            if (pick != not) return pick;
        }
        Power[] all = Power.values();
        for (int tries = 0; tries < 8; tries++) {
            Power p = all[rnd.nextInt(all.length)];
            if (p != not) return p;
        }
        return result;
    }

    /** A power rarer than r for the "so close" card (the next rarity up most often), or null if there is none. */
    private Power rarerThan(Rarity r, ThreadLocalRandom rnd) {
        List<Power> list = new ArrayList<>();
        List<Integer> weight = new ArrayList<>();
        int total = 0;
        for (Power p : cardPool) {
            int up = p.rarity().ordinal() - r.ordinal();
            if (up <= 0 || p == result) continue;
            int w = up == 1 ? 3 : up == 2 ? 2 : 1;
            list.add(p);
            weight.add(w);
            total += w;
        }
        if (total == 0) return null;
        int x = rnd.nextInt(total);
        for (int i = 0; i < list.size(); i++) {
            x -= weight.get(i);
            if (x < 0) return list.get(i);
        }
        return list.get(list.size() - 1);
    }

    /**
     * Fills the reel with random cards (more are added if it races on for long). Where it stops is only picked when the
     * brake comes down (placeWinner), and how long it spins doesn't depend on what it lands on.
     */
    private void buildStrip() {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = 0; i < 160; i++) strip.add(randomCard(rnd, null));
        startPos = 3.0;
        pos = startPos;
    }

    /**
     * Puts the rolled power on the reel at index w (far enough ahead that it isn't in the window yet), often with a
     * rarer power right after it ("so close") and sometimes right before it, and picks where on that card it stops.
     */
    private void placeWinner(int w, ThreadLocalRandom rnd) {
        while (strip.size() < w + 10) strip.add(randomCard(rnd, null));
        winner = w;
        strip.set(w, result);
        Rarity r = result.rarity();
        teaseAfter = false;
        if (r != Rarity.SECRET && rnd.nextDouble() < 0.55) {
            Power tease = rarerThan(r, rnd);
            if (tease != null) {
                strip.set(w + 1, tease);
                teaseAfter = true;
            }
        }
        if (r != Rarity.SECRET && rnd.nextDouble() < 0.3) {
            Power tease = rarerThan(r, rnd);
            if (tease != null) strip.set(w - 1, tease);
        }
        // never the very same power right beside it
        if (strip.get(w - 1) == result) strip.set(w - 1, randomCard(rnd, result));
        if (strip.get(w + 1) == result) strip.set(w + 1, randomCard(rnd, result));
        // it stops somewhere on the card; with a rarer one right after it, close to that one
        double land = teaseAfter ? 0.24 + rnd.nextDouble(0.17) : rnd.nextDouble(-0.38, 0.38);
        endPos = w + land;
    }

    /** The dark window, its violet frame, the golden marker with its arrows, and the name plate under it. */
    private void buildFrame() {
        float w = (float) (2 * halfWidth + 0.5);
        float h = cardH + 0.45f;
        double edge = h / 2.0;
        Location front = center.clone().add(toPlayer.clone().multiply(0.14));
        panel = own(dsp.quad(center.clone().add(ahead.clone().multiply(0.12)), PANEL, 175,
                Displays.quadTf(new Quaternionf(), 0.01f, h, new Vector3f()), Display.Billboard.CENTER, 0));
        frameTop = own(dsp.quad(center.clone().add(0, edge, 0).add(ahead.clone().multiply(0.1)), BRAND, 230,
                Displays.quadTf(new Quaternionf(), 0.01f, 0.035f, new Vector3f()), Display.Billboard.CENTER, 0));
        frameBottom = own(dsp.quad(center.clone().add(0, -edge, 0).add(ahead.clone().multiply(0.1)), BRAND, 230,
                Displays.quadTf(new Quaternionf(), 0.01f, 0.035f, new Vector3f()), Display.Billboard.CENTER, 0));
        dsp.animate(panel, Displays.quadTf(new Quaternionf(), w, h, new Vector3f()), 7, 1);
        dsp.animate(frameTop, Displays.quadTf(new Quaternionf(), w, 0.035f, new Vector3f()), 7, 1);
        dsp.animate(frameBottom, Displays.quadTf(new Quaternionf(), w, 0.035f, new Vector3f()), 7, 1);

        float mw = (float) (0.045 * zoom);
        marker = own(dsp.quad(front, GOLD, 235, Displays.quadTf(new Quaternionf(), mw, 0.01f, new Vector3f()),
                Display.Billboard.CENTER, 0));
        dsp.animate(marker, Displays.quadTf(new Quaternionf(), mw, h - 0.08f, new Vector3f()), 5, 6);
        float arrow = (float) (1.1 * zoom);
        arrowTop = own(dsp.text(front.clone().add(0, edge + 0.06, 0),
                Component.text("▼", TextColor.color(GOLD.asRGB())).decoration(TextDecoration.BOLD, true), 0.01f,
                Display.Billboard.CENTER, 0));
        arrowBottom = own(dsp.text(front.clone().add(0, -edge - 0.36 * zoom, 0),
                Component.text("▲", TextColor.color(GOLD.asRGB())).decoration(TextDecoration.BOLD, true), 0.01f,
                Display.Billboard.CENTER, 0));
        dsp.animate(arrowTop, scaleTf(arrow), 4, 8);
        dsp.animate(arrowBottom, scaleTf(arrow), 4, 8);

        plate = own(dsp.text(platePoint(), Component.text("…", NamedTextColor.GRAY), 0.7f, Display.Billboard.CENTER, 0));
        plate.setBackgroundColor(Color.fromARGB(150, 12, 0, 28));
        plate.setLineWidth(300);
        Fx.expandingRing(plugin, base.clone().add(0, 0.1, 0), 2.6, 10, BRAND, Color.WHITE);
    }

    /** Where the name plate stands: under the window (never in the ground). */
    private Location platePoint() {
        double y = Math.max(base.getY() + 0.12, center.getY() - (cardH + 0.45) / 2.0 - 0.95 * zoom);
        Location l = center.clone().add(toPlayer.clone().multiply(0.12));
        l.setY(y);
        return l;
    }

    /**
     * Marquee bulbs along the top and bottom edges of the window, like a casino sign. They light up one after another
     * from the middle out while the window opens, then chase around it: slowly while it waits, racing with the reel
     * while it spins (see chase).
     */
    private void buildBulbs() {
        double edge = (cardH + 0.45) / 2.0;
        int n = Math.max(7, (int) Math.round(2 * halfWidth / (0.55 * zoom)) + 1);
        float size = (float) (0.55 * zoom);
        for (int row = 0; row < 2; row++) {
            for (int i = 0; i < n; i++) {
                // the top row left to right, the bottom row right to left: lights going round the window
                int k = row == 0 ? i : n - 1 - i;
                double x = -halfWidth + k * (2 * halfWidth / (n - 1));
                Location at = center.clone().add(side.clone().multiply(x)).add(0, row == 0 ? edge : -edge, 0)
                        .add(toPlayer.clone().multiply(0.09));
                TextDisplay b = own(dsp.roundOrb(at, GOLD, 0.01f, 255, 0));
                if (b == null) continue;
                int delay = 6 + (int) Math.round(Math.abs(x / halfWidth) * 6);
                dsp.animate(b, Displays.roundTf(size), 3, delay);
                bulbs.add(b);
            }
        }
    }

    /**
     * The bulbs chase around the window: every third one is lit, the pattern moved by step, all in one colour. Only
     * the bulbs that change are sent to players (a display only updates when a value really changes).
     */
    private void chase(int step, Color color) {
        if (bulbs.isEmpty() || (step == bulbStep && color.equals(bulbColor))) return;
        boolean recolor = !color.equals(bulbColor);
        bulbStep = step;
        bulbColor = color;
        Component lit = Component.text("●", TextColor.color(color.asRGB()));
        for (int k = 0; k < bulbs.size(); k++) {
            TextDisplay b = bulbs.get(k);
            if (!b.isValid()) continue;
            if (recolor) b.text(lit);
            b.setTextOpacity((byte) (Math.floorMod(k - step, 3) == 0 ? 255 : 70));
        }
    }

    /** Every bulb at once: lit (on) or dim, in one colour. */
    private void allBulbs(boolean on, Color color) {
        Component lit = Component.text("●", TextColor.color(color.asRGB()));
        boolean recolor = !color.equals(bulbColor);
        bulbColor = color;
        bulbStep = Integer.MIN_VALUE;
        for (TextDisplay b : bulbs) {
            if (!b.isValid()) continue;
            if (recolor) b.text(lit);
            b.setTextOpacity((byte) (on ? 255 : 70));
        }
    }

    /**
     * The golden lever beside the window (roll.interactive): a shaft standing up from where it turns, with a red knob on
     * top. A click pulls it down (pullLever).
     */
    private void buildLever() {
        leverLength = (float) (0.78 * zoom);
        float w = (float) (0.075 * zoom);
        leverPivot = center.clone().add(side.clone().multiply(halfWidth + 0.62 * zoom)).add(0, -0.1 * zoom, 0)
                .add(toPlayer.clone().multiply(0.1));
        // the round block it turns on
        leverHub = own(dsp.roundOrb(leverPivot.clone().add(ahead.clone().multiply(0.03)), PANEL, 0.01f, 255, 0));
        if (leverHub != null) dsp.animate(leverHub, Displays.roundTf((float) (2.4 * zoom)), 4, 1);
        leverShaft = own(dsp.quad(leverPivot, GOLD, 240, Displays.quadTf(new Quaternionf(), w, 0.01f, new Vector3f()),
                Display.Billboard.CENTER, 0));
        if (leverShaft != null) {
            dsp.animate(leverShaft, Displays.quadTf(new Quaternionf(), w, leverLength, new Vector3f(0f, leverLength / 2f, 0f)), 5, 2);
        }
        leverKnob = own(dsp.roundOrb(leverPivot, LEVER_KNOB, 0.01f, 255, 0));
        if (leverKnob != null) {
            dsp.glide(leverKnob, leverPivot.clone().add(0, leverLength, 0), 5, 2);
            dsp.animate(leverKnob, Displays.roundTf((float) (1.5 * zoom)), 5, 2);
        }
        Fx.expandingRing(plugin, leverPivot.clone().add(0, leverLength * 0.5, 0), 0.7, 8, GOLD, Color.WHITE);
    }

    // =====================================================================================
    //                                     MAIN LOOP
    // =====================================================================================

    @Override
    public void run() {
        if (done) return;
        if (!player.isOnline()) {
            stop();
            cleanup();
            manager.finished(player);
            return;
        }
        if (!player.getWorld().equals(base.getWorld()) || player.getLocation().distanceSquared(base) > 24 * 24) {
            // teleported away in the middle of it: give them their power right away
            finish();
            return;
        }
        age++;
        tick++;
        if (skippable && phase != Phase.REVEAL && age >= 24 && age >= quietUntil && age % 40 == 24) {
            player.sendActionBar(Component.text("⇩ Sneak to skip", NamedTextColor.DARK_GRAY));
        }
        switch (phase) {
            case OPEN -> openTick();
            case READY -> readyTick();
            case SPIN -> spinTick();
            case SETTLE -> settleTick();
            case REVEAL -> revealTick();
        }
    }

    /**
     * A click (roll.interactive, RollManager.press): while the lever waits it pulls it, while the reel races it brings
     * the brake down. It only decides when the reel stops, never what it lands on (see placeWinner).
     */
    @Override
    public void press() {
        if (done || !interactive) return;
        if (phase == Phase.READY && tick >= 4) {
            pullLever();
        } else if (phase == Phase.SPIN && !braking && tick >= FREE_MIN) {
            brake(true);
        }
    }

    // =====================================================================================
    //                              1. OPEN: the window and the reel
    // =====================================================================================

    private void openTick() {
        // the cards pop in from the middle out
        if (tick >= 5) layout(startPos);
        if (tick % 3 == 0) {
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            Location from = center.clone().add(side.clone().multiply(rnd.nextDouble(-halfWidth, halfWidth)))
                    .add(0, rnd.nextDouble(-1.2, 1.2), 0).add(ahead.clone().multiply(rnd.nextDouble(0.5, 1.5)));
            dsp.spark(from, center, BRAND, 220, 0.12f, 8);
        }
        if (tick >= 12) chase(age / 4, GOLD);
        if (tick >= OPEN_TICKS) {
            if (interactive) startReady();
            else startSpin();
        }
    }

    // =====================================================================================
    //                              2. READY: the lever (roll.interactive)
    // =====================================================================================

    private void startReady() {
        phase = Phase.READY;
        tick = 0;
        buildLever();
        player.showTitle(Title.title(Component.empty(),
                Component.text("✦ Click to pull the lever ✦", TextColor.color(GOLD.asRGB())).decoration(TextDecoration.BOLD, true),
                Title.Times.times(Duration.ofMillis(150), Duration.ofMillis(2800), Duration.ofMillis(300))));
        actionBar(Component.text("⬇ Click to pull the lever!", NamedTextColor.YELLOW));
        sound(Sound.BLOCK_TRIPWIRE_ATTACH, 0.8f, 1.1f);
    }

    /** The lever waits for a click (its knob flashes), then pulls itself. The bulbs chase slowly. */
    private void readyTick() {
        layout(startPos);
        chase(age / 4, GOLD);
        if (tick % 12 == 6 && leverKnob != null && leverKnob.isValid()) {
            dsp.flash(leverKnob.getLocation(), GOLD, (float) (0.5 * zoom), 5);
        }
        if (tick % 20 == 0) actionBar(Component.text("⬇ Click to pull the lever!", NamedTextColor.YELLOW));
        if (tick >= READY_TICKS) pullLever();
    }

    /** The lever comes down with a clunk and springs back, and the reel shoots off. */
    private void pullLever() {
        if (phase != Phase.READY) return;
        float w = (float) (0.075 * zoom);
        if (leverShaft != null && leverShaft.isValid()) {
            // it swings down toward the player (the shaft looks shorter halfway, then points down)
            dsp.animate(leverShaft, Displays.quadTf(new Quaternionf(), w, leverLength * 0.8f,
                    new Vector3f(0f, -leverLength * 0.4f, 0f)), 3, 1);
            dsp.animate(leverShaft, Displays.quadTf(new Quaternionf(), w, leverLength,
                    new Vector3f(0f, leverLength / 2f, 0f)), 12, 12);
        }
        if (leverKnob != null && leverKnob.isValid() && leverPivot != null) {
            TextDisplay knob = leverKnob;
            Location top = leverPivot.clone().add(0, leverLength, 0);
            dsp.glide(knob, leverPivot.clone().add(0, -leverLength * 0.8, 0), 3, 1);
            // it springs back up later: its glide speed is set only then (a display glides at one speed at a time)
            afterTicks(11L, () -> {
                if (knob.isValid()) dsp.glide(knob, top, 12, 1);
            });
        }
        if (leverPivot != null) {
            Location low = leverPivot.clone().add(0, -leverLength * 0.8, 0);
            dsp.burst(low, TIER_THEMES[Rarity.LEGENDARY.ordinal()], 10, 0.8, 8);
            dsp.flash(low, Color.WHITE, (float) (0.9 * zoom), 4);
        }
        sound(Sound.BLOCK_PISTON_EXTEND, 0.9f, 0.8f);
        sound(Sound.BLOCK_TRIPWIRE_CLICK_ON, 1f, 0.7f);
        startSpin();
    }

    // =====================================================================================
    //                                 3. SPIN: the reel turns
    // =====================================================================================

    private void startSpin() {
        phase = Phase.SPIN;
        tick = 0;
        pos = startPos;
        speed = 0;
        braking = false;
        sound(Sound.ITEM_TRIDENT_RIPTIDE_1, 0.8f, 1.2f);
        sound(Sound.BLOCK_BEACON_POWER_SELECT, 0.7f, 1.4f);
        if (interactive) {
            player.showTitle(Title.title(Component.empty(),
                    Component.text("✋ Click to STOP! ✋", NamedTextColor.RED).decoration(TextDecoration.BOLD, true),
                    Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(2600), Duration.ofMillis(300))));
            actionBar(Component.text("✋ Click to stop the reel!", NamedTextColor.RED));
        }
    }

    /**
     * It races (getting up to speed after the lever) until the click or the time is up, then the brake: from there it
     * slows down over about five seconds, fast at first and slower and slower, and stops where placeWinner put the
     * power.
     */
    private void spinTick() {
        double before = pos;
        if (!braking) {
            speed = TOP_SPEED * Math.min(1.0, (tick + 1) / (double) SPEED_UP_TICKS);
            pos += speed;
            if (interactive && tick % 20 == 0 && tick > 0) actionBar(Component.text("✋ Click to stop the reel!", NamedTextColor.RED));
            if (tick >= (interactive ? FREE_MAX : FREE_AUTO)) brake(false);
        }
        double u = 0;
        if (braking) {
            int bt = tick - brakeStart;
            u = Math.min(1.0, bt / (double) brakeTicks);
            double eased = 1 - Math.pow(1 - u, 4);
            pos = brakeFrom + (endPos - brakeFrom) * eased;
            bar.progress((float) clamp(eased, 0, 1));
            // the last stretch: a heartbeat, then a soft drumroll under it
            if (u > 0.72 && tick % 10 == 0) sound(Sound.ENTITY_WARDEN_HEARTBEAT, 0.7f, 0.9f + (float) u * 0.4f);
            if (u > 0.86 && u < 0.99 && tick % 2 == 0) sound(Sound.BLOCK_NOTE_BLOCK_BASEDRUM, 0.22f + (float) (u - 0.86) * 2f, 1.6f);
        }
        double moved = pos - before;
        layout(pos);
        underMarker(u, moved);
        if (moved > 0.3) trail(moved);
        // the bulbs race with the reel, gold while it is fast, the colour of the card under the marker once it is slow
        Power under = cardAt((int) Math.floor(pos + 0.5));
        chase((int) Math.floor(pos * 2), moved < 0.3 && under != null ? rarityColor(under.rarity()) : GOLD);
        if (braking && tick - brakeStart >= brakeTicks) {
            phase = Phase.SETTLE;
            tick = 0;
            slideFrom = pos;
            // the reel stops: a soft clunk, then a breath before it settles
            sound(Sound.BLOCK_ANVIL_LAND, 0.25f, 1.9f);
        }
    }

    /**
     * The brake comes down (clicked = the player did it): the power is put on the reel as far ahead as the reel needs
     * to slow down from this speed, and from here it slows to it. A clunk, and sparks fly off the marker.
     */
    private void brake(boolean clicked) {
        if (braking) return;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double v = Math.max(0.4, speed);
        int planned = 104 + rnd.nextInt(22);
        // a quartic ease-out that starts at speed v covers v * ticks / 4 cards
        int w = (int) Math.floor(pos + v * planned / 4.0);
        w = Math.max(w, (int) Math.ceil(pos + visibleSlots) + 3);
        placeWinner(w, rnd);
        brakeFrom = pos;
        brakeTicks = (int) Math.round(clamp(4.0 * (endPos - brakeFrom) / v, 70, 170));
        brakeStart = tick;
        braking = true;
        bestSeen = -1;
        sound(Sound.BLOCK_IRON_DOOR_CLOSE, clicked ? 0.9f : 0.6f, 0.7f);
        sound(Sound.BLOCK_TRIPWIRE_CLICK_OFF, 1f, 0.6f);
        Location front = center.clone().add(toPlayer.clone().multiply(0.16));
        double edge = (cardH + 0.45) / 2.0;
        for (int i = 0; i < 6; i++) {
            double y = (i % 2 == 0 ? 1 : -1) * edge;
            Location from = front.clone().add(0, y, 0);
            Location to = from.clone().add(side.clone().multiply(-0.6 - rnd.nextDouble(0.9))).add(0, rnd.nextDouble(-0.4, 0.4), 0);
            dsp.spark(from, to, i % 3 == 0 ? Color.WHITE : GOLD, 235, 0.1f, 6);
        }
        if (clicked) actionBar(Component.text("✦ The reel slows down...", NamedTextColor.GOLD));
    }

    /** The power on the reel at index i, or null outside it. */
    private Power cardAt(int i) {
        return i >= 0 && i < strip.size() ? strip.get(i) : null;
    }

    /**
     * A card crossed the marker: a tick (higher as the reel slows), the marker takes its colour, the plate its name.
     * While it slows down, every card rarer than any before it (from Epic up) rings out with a flash.
     */
    private void underMarker(double u, double speed) {
        int under = (int) Math.floor(pos + 0.5);
        if (under == lastUnder) return;
        lastUnder = under;
        Power p = cardAt(under);
        if (p == null) return;
        if (age - lastClick >= 2) {
            lastClick = age;
            sound(Sound.BLOCK_NOTE_BLOCK_HAT, 0.55f, (float) (0.8 + u * 1.0));
        }
        if (marker != null) marker.setBackgroundColor(argb(235, rarityColor(p.rarity())));
        int rank = p.rarity().ordinal();
        if (braking && speed < 0.35 && rank >= Rarity.EPIC.ordinal() && rank > bestSeen) {
            bestSeen = rank;
            dsp.flash(center.clone().add(toPlayer.clone().multiply(0.12)), rarityColor(p.rarity()), (float) (1.6 * zoom), 6);
            sound(Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.9f, note(7 + 2 * (rank - Rarity.EPIC.ordinal())));
        }
        // the name only once it is slow enough to read
        if (plate != null) {
            if (speed < 0.3) {
                plate.text(nameFor(p));
                plateBlank = false;
            } else if (!plateBlank) {
                plate.text(Component.text("…", NamedTextColor.GRAY));
                plateBlank = true;
            }
        }
    }

    /** At speed: streaks of light race along the frame. */
    private void trail(double speed) {
        double edge = (cardH + 0.45) / 2.0;
        for (int i = 0; i < 2; i++) {
            double y = i == 0 ? edge : -edge;
            Location from = center.clone().add(side.clone().multiply(halfWidth)).add(0, y, 0).add(toPlayer.clone().multiply(0.05));
            Location to = from.clone().add(side.clone().multiply(-Math.min(halfWidth * 2, speed * 6)));
            dsp.spark(from, to, i == 0 ? BRAND : Color.WHITE, 200, 0.08f, 6);
        }
    }

    // =====================================================================================
    //                            3. SETTLE: into the middle
    // =====================================================================================

    /**
     * The near miss first, when a rarer power sits right after the card (it creeps toward it and falls back), then a
     * breath, the slide into the middle, the rarity climb and on to the reveal.
     */
    private void settleTick() {
        int nudge = teaseAfter ? CREEP_TICKS + TEASE_HOLD : 0;
        if (tick <= nudge) {
            nudgeTick(tick);
            return;
        }
        // after a near miss the reel has held its breath already
        int t = tick - nudge - (teaseAfter ? 0 : HOLD_TICKS);
        if (t >= 1 && t <= SLIDE_TICKS) {
            double u = t / (double) SLIDE_TICKS;
            double e = u * u * (3 - 2 * u);
            pos = slideFrom + (winner - slideFrom) * e;
            layout(pos);
        }
        if (t == SLIDE_TICKS + 1) lockIn();
        if (t > SLIDE_TICKS + 1 && t < revealAt && t % 3 == 0) allBulbs(t % 6 == 0, bulbColor);
        if (t >= revealAt) startReveal();
    }

    /**
     * "So close": the reel creeps on toward the rarer card right after the power, to just before it would tick over,
     * holds there with a heartbeat and the rarer one's name showing... and falls back with a clunk.
     */
    private void nudgeTick(int k) {
        Power tease = cardAt(winner + 1);
        if (k <= CREEP_TICKS) {
            double u = k / (double) CREEP_TICKS;
            double e = u * u * (3 - 2 * u);
            pos = endPos + (winner + 0.47 - endPos) * e;
            layout(pos);
            if (k % 4 == 0) sound(Sound.BLOCK_NOTE_BLOCK_HAT, 0.35f, 1.9f);
        }
        if (k == CREEP_TICKS && tease != null) {
            sound(Sound.ENTITY_WARDEN_HEARTBEAT, 0.9f, 1.25f);
            sound(Sound.BLOCK_BELL_RESONATE, 0.5f, 1.4f);
            if (plate != null) plate.text(nameFor(tease));
            if (marker != null) marker.setBackgroundColor(argb(240, rarityColor(tease.rarity())));
            chase(bulbStep + 1, rarityColor(tease.rarity()));
            actionBar(Component.text("✦ So close... ", NamedTextColor.GRAY).append(tease.rarity().display()));
        }
        if (k == CREEP_TICKS + TEASE_HOLD) {
            // it falls back onto the power
            slideFrom = pos;
            sound(Sound.ITEM_SHIELD_BLOCK, 0.6f, 0.8f);
            sound(Sound.BLOCK_ANVIL_LAND, 0.3f, 1.6f);
            if (plate != null) plate.text(nameFor(result));
            if (marker != null) marker.setBackgroundColor(argb(235, rarityColor(result.rarity())));
        }
    }

    /**
     * The card is in the middle and powers up through the rarities, one step every CLIMB_STEP ticks (grey, blue,
     * purple, gold, red, violet) until it reaches its own: none for Common, five steps for VoidBorn. Each step lights
     * the card, the marker and the bulbs in that rarity's colour with a chime a little higher. Then the real lock:
     * a flash, a ring, a fanfare and its odds.
     */
    private void lockIn() {
        Rarity r = result.rarity();
        climbTicks = r.ordinal() * CLIMB_STEP;
        revealAt = SLIDE_TICKS + 8 + climbTicks;
        if (plate != null) plate.text(nameFor(result));
        for (int s = 0; s < r.ordinal(); s++) {
            Rarity step = Rarity.values()[s];
            int at = s * CLIMB_STEP;
            if (at == 0) climbStep(step, s);
            else afterTicks(at, () -> climbStep(step, step.ordinal()));
        }
        if (climbTicks == 0) locked();
        else afterTicks(climbTicks, this::locked);
    }

    /** One step of the climb: everything in this rarity's colour, a small flash and a chime. */
    private void climbStep(Rarity step, int s) {
        if (phase != Phase.SETTLE) return;
        Color c = rarityColor(step);
        Card card = shown.get(winner);
        if (card != null && card.back.isValid()) card.back.setBackgroundColor(argb(235, c));
        if (marker != null) marker.setBackgroundColor(argb(240, c));
        allBulbs(true, c);
        dsp.flash(center.clone().add(toPlayer.clone().multiply(0.1)), c, (1.3f + 0.3f * s) * (float) zoom, 4);
        bar.name(step.display());
        bar.color(barColor(step));
        sound(Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, note(5 + 2 * s));
        sound(Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f, note(5 + 2 * s));
    }

    /** The real lock: it lights up in its own rarity's colour, a fanfare plays and the odds show. */
    private void locked() {
        if (phase != Phase.SETTLE) return;
        Rarity r = result.rarity();
        Color rc = rarityColor(r);
        Card c = shown.get(winner);
        dsp.flash(center, Color.WHITE, 2.0f * (float) zoom, 5);
        dsp.flash(center, rc, 3.2f * (float) zoom, 9);
        TextDisplay ring = own(dsp.roundRing(center.clone().add(toPlayer.clone().multiply(0.1)), rc, 0.5f, 240, 12));
        if (ring != null) dsp.animate(ring, Displays.roundTf((float) (cardH * 2.6 / 0.2)), 8, 1);
        if (c != null && c.back.isValid()) c.back.setBackgroundColor(argb(235, rc));
        if (marker != null) marker.setBackgroundColor(argb(240, rc));
        allBulbs(true, rc);
        dsp.shockwave(center, TIER_THEMES[r.ordinal()], 0.3, 2.4, 18, 8, 0.2f);
        bar.name(r.display());
        bar.color(barColor(r));
        bar.progress(1f);
        // a little fanfare that ends on a high note: two notes for Common, all seven for VoidBorn
        fanfare(Sound.BLOCK_NOTE_BLOCK_BELL, 2 + r.ordinal(), 0.8f);
        String chance = oneIn(r);
        Component locked = Component.text("✔ ", NamedTextColor.GREEN).decoration(TextDecoration.BOLD, true).append(r.display());
        if (!chance.isEmpty()) locked = locked.append(Component.text("  ·  " + chance, NamedTextColor.GRAY));
        actionBar(locked);
    }

    // =====================================================================================
    //                            4. REVEAL: the power becomes yours
    // =====================================================================================

    private void startReveal() {
        phase = Phase.REVEAL;
        tick = 0;
        Theme t = result.theme();
        Rarity r = result.rarity();
        Color rc = rarityColor(r);

        // every other card drops out of the reel, the ones beside the power last
        Card win = shown.remove(winner);
        for (Map.Entry<Integer, Card> e : shown.entrySet()) {
            dropCard(e.getValue(), Math.max(0, 5 - Math.abs(e.getKey() - winner)));
        }
        shown.clear();

        // the power takes the stage, under its rarity
        if (win != null && win.icon.isValid()) {
            hero = win.icon;
            shrinkAway(win.back, 10);
        } else {
            hero = own(dsp.item(center.clone().add(toPlayer.clone().multiply(0.06)), Heads.of(result),
                    Displays.orbTf(new Quaternionf(), 0.01f), 0));
            hero.setBillboard(Display.Billboard.CENTER);
        }
        dsp.glide(hero, heroPoint(), 6, 1);
        dsp.animate(hero, Displays.orbTf(new Quaternionf(), 1.7f * (float) zoom), 8, 1);
        if (glow) {
            hero.setGlowing(true);
            hero.setGlowColorOverride(t.rawPrimary());
        }
        // VoidBorn breaks the window before it goes
        if (r == Rarity.SECRET) shatter();
        for (TextDisplay d : new TextDisplay[]{panel, frameTop, frameBottom, marker, arrowTop, arrowBottom}) {
            if (d != null) shrinkAway(d, 8);
        }
        panel = null;
        frameTop = null;
        frameBottom = null;
        marker = null;
        arrowTop = null;
        arrowBottom = null;
        // the machine goes too: the bulbs one after another, and the lever
        for (int k = 0; k < bulbs.size(); k++) {
            TextDisplay b = bulbs.get(k);
            if (b.isValid()) shrinkAway(b, 3 + k % 6);
        }
        bulbs.clear();
        for (TextDisplay d : new TextDisplay[]{leverShaft, leverKnob, leverHub}) {
            if (d != null && d.isValid()) shrinkAway(d, 6);
        }
        leverShaft = null;
        leverKnob = null;
        leverHub = null;
        // the name plate makes room: the power's name flies together there, letter by letter
        if (plate != null) shrinkAway(plate, 4);
        plate = null;
        forgeName();
        Component rarity = Component.text("★".repeat(r.stars()) + " " + r.label().toUpperCase(Locale.ROOT) + " " + "★".repeat(r.stars()),
                r.color()).decoration(TextDecoration.BOLD, true);
        banner = own(dsp.text(center.clone().add(0, 0.95 * zoom, 0).add(toPlayer.clone().multiply(0.25)), rarity, 0.01f,
                Display.Billboard.CENTER, 0));
        dsp.animate(banner, scaleTf((float) ((r.ordinal() >= Rarity.LEGENDARY.ordinal() ? 1.5 : 1.15) * zoom)), 6, 1);

        Location mid = heroPoint();
        dsp.flash(mid, Color.WHITE, 3f, 7);
        dsp.flash(mid, t.primary(), 4.2f, 10);
        dsp.shockwave(mid, t, 0.4, 3.2, 24, 10, 0.24f);
        dsp.burst(mid, t, 22, 2.4, 12);
        dsp.runeCircle(base.clone().add(0, 0.25, 0), t, 1.8, 8, 60, 1.1f, 0);
        Fx.expandingRing(plugin, base.clone().add(0, 0.1, 0), 3.0 + r.ordinal() * 0.5, 12, rc, Color.WHITE);
        confetti(t, r);
        // the rarer it is, the bigger it gets
        if (r.ordinal() >= Rarity.LEGENDARY.ordinal()) {
            dsp.pillar(base.clone(), t.primary(), 140, 1.4f + (r.ordinal() - 3) * 0.4f, 18f, 4, 40);
            dsp.pillar(base.clone(), t.accent(), 240, 0.4f, 20f, 3, 36);
            goldenRain();
            notifyNearby(r);
            if (sky) {
                // the player's own sky darkens: dusk for Legendary, night for Mythic, a storm for VoidBorn
                player.setPlayerTime(r == Rarity.LEGENDARY ? 12800L : 18000L, false);
                if (r == Rarity.SECRET) player.setPlayerWeather(WeatherType.DOWNFALL);
                skyChanged = true;
            }
        }
        if (r.ordinal() >= Rarity.MYTHIC.ordinal()) {
            for (int i = 0; i < 4; i++) {
                double a = i * TAU / 4 + 0.4;
                Location g = base.clone().add(side.clone().multiply(Math.cos(a) * 3)).add(ahead.clone().multiply(Math.sin(a) * 2));
                dsp.strike(g, rc, Color.WHITE, 0.4f, 16, 10);
            }
        }
        if (r == Rarity.SECRET) dsp.voidHole(mid.clone().add(ahead.clone().multiply(1.4)), t, 3.0f, 40);
        bar.name(result.title());
        bar.color(barColor(r));
        bar.overlay(BossBar.Overlay.PROGRESS);
        bar.progress(1f);
        sound(Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
        sound(t.cast(), 1f, 1f);
        sound(Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 0.9f);
        if (r.ordinal() >= Rarity.LEGENDARY.ordinal()) sound(Sound.ENTITY_ENDER_DRAGON_GROWL, 0.6f, 1.2f);
        if (r == Rarity.SECRET) sound(Sound.ENTITY_WARDEN_SONIC_BOOM, 0.8f, 0.7f);
        absorbed = new boolean[Power.SLOTS];
        int count = FIREWORKS[r.ordinal()];
        shots = !fireworks ? 0 : skipped ? (count + 1) / 2 : count;
    }

    /**
     * The power's name flies together under it, letter by letter: each letter shoots in from somewhere around the window
     * and snaps into place with a crystal click, a little higher each time, in the power's colours from one end to the
     * other. Once every letter is there, a shine runs across the name.
     */
    private void forgeName() {
        String name = result.displayName().toUpperCase(Locale.ROOT);
        int n = name.length();
        if (n == 0) return;
        Theme t = result.theme();
        Location mid = platePoint();
        // a bold capital is 7 pixels wide, 0.025 blocks each at scale 1; long names get smaller to fit the window
        float scale = (float) Math.min(1.6 * zoom, 2 * halfWidth * 0.92 / (n * 0.175));
        double advance = 0.175 * scale;
        int step = skipped ? 1 : 2;
        TextColor from = readable(t.primary());
        TextColor to = readable(t.accent());
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = 0; i < n; i++) {
            char ch = name.charAt(i);
            if (Character.isWhitespace(ch)) continue;
            Location slot = mid.clone().add(side.clone().multiply((i - (n - 1) / 2.0) * advance));
            Location start = center.clone().add(side.clone().multiply(rnd.nextDouble(-halfWidth, halfWidth)))
                    .add(0, rnd.nextDouble(-0.8, 1.4), 0).add(toPlayer.clone().multiply(rnd.nextDouble(0.2, 1.0)));
            Component text = Component.text(String.valueOf(ch), mixColor(from, to, n <= 1 ? 0 : i / (double) (n - 1)))
                    .decoration(TextDecoration.BOLD, true);
            TextDisplay d = own(dsp.text(start, text, 0.01f, Display.Billboard.CENTER, 0));
            if (d == null) continue;
            int delay = 2 + step * i;
            dsp.glide(d, slot, 6, delay);
            dsp.animate(d, scaleTf(scale), 6, delay);
            letters.add(d);
            letterText.add(text);
            int k = i;
            Color spark = i % 2 == 0 ? t.primary() : t.accent();
            afterTicks(delay + 6L, () -> {
                sound(Sound.BLOCK_AMETHYST_CLUSTER_PLACE, 0.7f, note(4 + Math.min(10, k)));
                dsp.sprite(slot.clone().add(0, 0.2 * scale, 0), spark, 230, 0.22f, 5);
            });
        }
        // the shine: each letter goes white for a moment, one after another
        int sweep = 2 + step * n + 8;
        for (int j = 0; j < letters.size(); j++) {
            TextDisplay d = letters.get(j);
            Component normal = letterText.get(j);
            Component white = normal.color(NamedTextColor.WHITE);
            afterTicks(sweep + j, () -> {
                if (d.isValid()) d.text(white);
            });
            afterTicks(sweep + j + 3L, () -> {
                if (d.isValid()) d.text(normal);
            });
        }
        afterTicks(sweep, () -> sound(Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 0.8f, 1.3f));
    }

    /** VoidBorn breaks the window: shards of it fly out in every direction with a crash. */
    private void shatter() {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double h = (cardH + 0.45) / 2.0;
        Color violet = rarityColor(Rarity.SECRET);
        for (int i = 0; i < 24; i++) {
            Location from = center.clone().add(side.clone().multiply(rnd.nextDouble(-halfWidth, halfWidth)))
                    .add(0, rnd.nextDouble(-h, h), 0);
            Vector out = from.toVector().subtract(center.toVector());
            if (out.lengthSquared() < 1e-4) out = side.clone();
            Location to = from.clone().add(out.normalize().multiply(1.5 + rnd.nextDouble(2.0)))
                    .add(toPlayer.clone().multiply(rnd.nextDouble(0.2, 1.4))).add(0, rnd.nextDouble(-1.5, 0.8), 0);
            Color c = i % 3 == 0 ? Color.WHITE : i % 3 == 1 ? violet : PANEL;
            dsp.spark(from, to, c, 240, 0.16f + rnd.nextFloat() * 0.12f, 10 + rnd.nextInt(6));
        }
        dsp.flash(center, violet, (float) (4.0 * zoom), 6);
        sound(Sound.BLOCK_GLASS_BREAK, 1f, 0.6f);
        sound(Sound.BLOCK_AMETHYST_CLUSTER_BREAK, 1f, 0.5f);
    }

    /**
     * Confetti of light rains down over the whole scene for about a second, in the power's colours, its rarity's and
     * white: more pieces for rarer powers (roll.fireworks).
     */
    private void confetti(Theme t, Rarity r) {
        if (!fireworks) return;
        double top = Math.min(ceiling - 0.3, center.getY() - base.getY() + 2.6);
        if (top < 1.2) return;
        Color[] colors = {t.primary(), t.accent(), rarityColor(r), Color.WHITE};
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = 0; i < CONFETTI[r.ordinal()]; i++) {
            afterTicks(1L + rnd.nextInt(18), () -> {
                ThreadLocalRandom q = ThreadLocalRandom.current();
                Location from = base.clone().add(side.clone().multiply(q.nextDouble(-halfWidth - 0.6, halfWidth + 0.6)))
                        .add(toPlayer.clone().multiply(q.nextDouble(-0.3, 1.2))).add(0, top, 0);
                Location to = from.clone().add(side.clone().multiply(q.nextDouble(-0.8, 0.8)))
                        .add(toPlayer.clone().multiply(q.nextDouble(-0.3, 0.5)));
                to.setY(base.getY() + 0.1);
                dsp.spark(from, to, colors[q.nextInt(colors.length)], 235, 0.09f + q.nextFloat() * 0.07f, 22 + q.nextInt(10));
            });
        }
        sound(Sound.ENTITY_ALLAY_ITEM_THROWN, 0.8f, 1.4f);
    }

    /** Legendary and up: a shower of gold and white falls all around the player for two seconds (roll.fireworks). */
    private void goldenRain() {
        if (!fireworks) return;
        Location feet = player.getLocation();
        double top = Math.min(headroom(feet) - 0.3, 3.8);
        if (top < 1.6) return;
        for (int wave = 0; wave < 8; wave++) {
            afterTicks(1L + wave * 5L, () -> {
                ThreadLocalRandom q = ThreadLocalRandom.current();
                for (int i = 0; i < 4; i++) {
                    double a = q.nextDouble(TAU);
                    double d = q.nextDouble(0.6, 2.4);
                    Location from = feet.clone().add(Math.cos(a) * d, top, Math.sin(a) * d);
                    Location to = from.clone().add(q.nextDouble(-0.3, 0.3), 0, q.nextDouble(-0.3, 0.3));
                    to.setY(feet.getY() + 0.1);
                    dsp.spark(from, to, q.nextInt(3) == 0 ? Color.WHITE : GOLD, 235, 0.1f, 18 + q.nextInt(8));
                }
            });
        }
        sound(Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 0.8f, 1.1f);
    }

    /** A card leaves the reel: it falls and shrinks away (later the closer it was to the power). */
    private void dropCard(Card c, int delay) {
        if (c.icon.isValid()) {
            Location down = c.icon.getLocation().add(0, -1.6, 0).add(ahead.clone().multiply(0.4));
            dsp.glide(c.icon, down, 8, 1 + delay);
            dsp.animate(c.icon, Displays.orbTf(new Quaternionf().rotateZ(1.5f), 0.01f), 8, 1 + delay);
            removeLater(c.icon, 10 + delay);
        }
        if (c.back.isValid()) {
            Location down = c.back.getLocation().add(0, -1.6, 0).add(ahead.clone().multiply(0.4));
            dsp.glide(c.back, down, 8, 1 + delay);
            dsp.animate(c.back, Displays.quadTf(new Quaternionf(), 0.01f, 0.01f, new Vector3f()), 8, 1 + delay);
            removeLater(c.back, 10 + delay);
        }
    }

    /** Where the power floats once it is revealed: the middle of the window, a little toward the player. */
    private Location heroPoint() {
        return center.clone().add(toPlayer.clone().multiply(0.3));
    }

    private void revealTick() {
        Theme t = result.theme();
        int n = Power.SLOTS;
        int gap = skipped ? 2 : 3;
        int first = 10;
        int absorbStart = first + gap * n + (skipped ? 6 : 14);
        // its abilities appear around it, circle it, then sink into it one by one
        for (int j = 0; j < n; j++) {
            if (tick == first + gap * j) spawnName(j, n);
            if (tick == absorbStart + 4 * j) absorbName(j, n);
        }
        if (tick % 2 == 0) placeNames(n, gap, first);
        // fireworks of light (roll.fireworks), in the power's colours and the rarity's
        int every = skipped ? 3 : 4;
        if (tick >= 3 && (tick - 3) % every == 0) {
            int j = (tick - 3) / every;
            if (j < shots) firework(j, j % 2 == 0 ? t : TIER_THEMES[result.rarity().ordinal()]);
        }
        int flyAt = absorbStart + 4 * n + 4;
        if (tick < flyAt && tick % 3 == 0) {
            Fx.ring(heroPoint(), toPlayer, (0.9 + (tick % 12) * 0.05) * zoom, 14, tick * 0.2, t.primary(), 0.9f);
        }
        if (tick == flyAt) flyToPlayer();
        if (tick >= flyAt + 9) finish();
    }

    /** "• Spear of Nothing" (the ultimate: "✦ Devourer of Stars") appears around the power ("• ? ? ?" if not chosen yet). */
    private void spawnName(int j, int n) {
        Theme t = result.theme();
        int number = plugin.powers().chosen(player, j + 1);
        AbilitySpec a = number > 0 ? plugin.powers().spec(result, number) : null;
        boolean ult = Power.isUltimateSlot(j + 1);
        Component c = Component.text((ult ? "✦ " : "• ") + (a != null ? a.name() : "? ? ?"), t.text()).decoration(TextDecoration.BOLD, ult);
        TextDisplay d = own(dsp.text(heroPoint(), c, 0.01f, Display.Billboard.CENTER, 0));
        Location at = namePoint(j, n);
        dsp.glide(d, at, 4, 1);
        dsp.animate(d, scaleTf((float) ((ult ? 0.7 : 0.58) * zoom)), 4, 1);
        names.add(d);
        dsp.sprite(at, t.accent(), 230, 0.3f, 8);
        sound(Sound.BLOCK_NOTE_BLOCK_CHIME, 0.7f, note(6 + j));
    }

    /** The ability names circle the power slowly (each once it has arrived). */
    private void placeNames(int n, int gap, int first) {
        for (int j = 0; j < names.size(); j++) {
            if (j < absorbed.length && absorbed[j]) continue;
            if (tick < first + gap * j + 5) continue;
            TextDisplay d = names.get(j);
            if (!d.isValid()) continue;
            d.setTeleportDuration(2);
            d.teleport(namePoint(j, n));
        }
    }

    private Location namePoint(int j, int n) {
        double a = tick * 0.07 + j * TAU / Math.max(1, n) + Math.PI / 2;
        return heroPoint().add(side.clone().multiply(Math.cos(a) * 1.5 * zoom)).add(0, Math.sin(a) * 0.95 * zoom, 0)
                .add(toPlayer.clone().multiply(0.1));
    }

    /** One ability sinks into the power, which swells a little more each time, one note higher each time. */
    private void absorbName(int j, int n) {
        if (j >= names.size()) return;
        Theme t = result.theme();
        if (j < absorbed.length) absorbed[j] = true;
        TextDisplay d = names.get(j);
        dsp.glide(d, heroPoint(), 4, 1);
        dsp.animate(d, scaleTf(0.01f), 4, 1);
        removeLater(d, 6);
        float share = (j + 1) / (float) Math.max(1, n);
        dsp.flash(heroPoint(), t.accent(), (1.2f + 0.6f * share) * (float) zoom, 5);
        if (hero != null) {
            dsp.animate(hero, Displays.orbTf(new Quaternionf().rotateZ(0.6f * share), (1.7f + 0.36f * share) * (float) zoom), 3, 1);
        }
        sound(Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.9f, note(7 + j));
        sound(Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.4f, 1.2f + 0.6f * share);
    }

    /** The power flies into the player's chest. */
    private void flyToPlayer() {
        Theme t = result.theme();
        Location chest = player.getEyeLocation().add(0, -0.45, 0);
        if (hero != null) {
            dsp.glide(hero, chest, 8, 1);
            dsp.animate(hero, Displays.orbTf(new Quaternionf().rotateZ(3f), 0.08f), 8, 1);
        }
        Fx.line(heroPoint(), chest, 0.3, t.primary(), 1.0f);
        if (plate != null) shrinkAway(plate, 5);
        if (banner != null) shrinkAway(banner, 6);
        // the name goes with it, letter by letter
        for (int j = 0; j < letters.size(); j++) {
            TextDisplay d = letters.get(j);
            if (!d.isValid()) continue;
            dsp.glide(d, chest, 7, 1 + j / 2);
            dsp.animate(d, scaleTf(0.01f), 7, 1 + j / 2);
            removeLater(d, 9 + j / 2);
        }
        letters.clear();
        letterText.clear();
        sound(Sound.ENTITY_ILLUSIONER_CAST_SPELL, 1f, 1.2f);
        sound(Sound.BLOCK_BEACON_ACTIVATE, 0.8f, 1.6f);
        // it's theirs: a major chord
        chord(Sound.BLOCK_NOTE_BLOCK_BELL, 0.7f);
    }

    // =====================================================================================
    //                                  THE CARDS ON THE REEL
    // =====================================================================================

    /** Shows the cards around position at on the reel: new ones pop in, ones that left the window go away. */
    private void layout(double at) {
        int lo = (int) Math.ceil(at - visibleSlots);
        int hi = (int) Math.floor(at + visibleSlots);
        Iterator<Map.Entry<Integer, Card>> it = shown.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Card> e = it.next();
            int i = e.getKey();
            if (i < lo || i > hi) {
                removeCard(e.getValue());
                it.remove();
            }
        }
        for (int i = Math.max(0, lo); i <= Math.min(strip.size() - 1, hi); i++) {
            double x = (i - at) * spacing;
            Card c = shown.get(i);
            if (c == null) shown.put(i, spawnCard(i, x));
            else placeCard(c, x);
        }
    }

    private Card spawnCard(int i, double x) {
        Power p = strip.get(i);
        Location at = slotPoint(x);
        float f = lens(x);
        // while the window opens they pop in from the middle out, later at once
        int delay = phase == Phase.OPEN ? 1 + (int) Math.round(Math.abs(x / spacing) * 2) : 1;
        TextDisplay back = own(dsp.quad(at.clone().add(ahead.clone().multiply(0.04)), cardColor(p), cardAlpha(x),
                Displays.quadTf(new Quaternionf(), 0.01f, 0.01f, new Vector3f()), Display.Billboard.CENTER, 0));
        ItemDisplay icon = own(dsp.item(at.clone().add(toPlayer.clone().multiply(0.06)), Heads.of(p),
                Displays.orbTf(new Quaternionf(), 0.01f), 0));
        icon.setBillboard(Display.Billboard.CENTER);
        back.setTeleportDuration(2);
        icon.setTeleportDuration(2);
        dsp.animate(back, Displays.quadTf(new Quaternionf(), cardW * f, cardH * f, new Vector3f()), 3, delay);
        dsp.animate(icon, Displays.orbTf(new Quaternionf(), ICON * (float) zoom * f), 3, delay);
        Card c = new Card(p, icon, back, age + delay + 3);
        c.lastX = x;
        return c;
    }

    /** Moves a card to x along the reel: bigger and brighter the closer it is to the marker. */
    private void placeCard(Card c, double x) {
        boolean moved = Double.isNaN(c.lastX) || Math.abs(x - c.lastX) > 0.0005;
        c.lastX = x;
        if (!moved && age < c.readyAt) return;
        Location at = slotPoint(x);
        float f = lens(x);
        boolean sized = age >= c.readyAt;
        if (c.back.isValid()) {
            if (moved) c.back.teleport(at.clone().add(ahead.clone().multiply(0.04)));
            if (sized && moved) {
                c.back.setInterpolationDelay(0);
                c.back.setInterpolationDuration(2);
                c.back.setTransformation(Displays.quadTf(new Quaternionf(), cardW * f, cardH * f, new Vector3f()));
                c.back.setBackgroundColor(argb(cardAlpha(x), cardColor(c.power)));
            }
        }
        if (c.icon.isValid()) {
            if (moved) c.icon.teleport(at.clone().add(toPlayer.clone().multiply(0.06)));
            if (sized && moved) {
                c.icon.setInterpolationDelay(0);
                c.icon.setInterpolationDuration(2);
                c.icon.setTransformation(Displays.orbTf(new Quaternionf(), ICON * (float) zoom * f));
            }
        }
    }

    private void removeCard(Card c) {
        dsp.remove(c.icon);
        dsp.remove(c.back);
    }

    /** A point on the reel, x blocks to the right of the marker (as the player sees it). */
    private Location slotPoint(double x) {
        return center.clone().add(side.clone().multiply(x));
    }

    /** 1 at the marker, smaller toward the ends of the window. */
    private float lens(double x) {
        float e = (float) Math.min(1.0, Math.abs(x) / halfWidth);
        return 1f - 0.45f * e * e;
    }

    /** Card backs fade toward the ends of the window. */
    private int cardAlpha(double x) {
        double e = Math.min(1.0, Math.abs(x) / halfWidth);
        return (int) Math.round(clamp(165 - 105 * e, 50, 255));
    }

    /** A card's back: its rarity's colour, a little darker so the icon stands out. */
    private static Color cardColor(Power p) {
        return Color.fromRGB(mix(p.rarity().color().value(), 0x000000, 0.25));
    }

    // =====================================================================================
    //                                SKIP, FINISH, CLEANUP
    // =====================================================================================

    /** Sneaking skips to the reveal: the reel jumps to the power at once. */
    @Override
    public void skip() {
        if (done || phase == Phase.REVEAL || age < 20) return;
        skipped = true;
        Iterator<Map.Entry<Integer, Card>> it = shown.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Card> e = it.next();
            // (before the brake no card is the power yet: winner is -1 and every card goes)
            if (e.getKey() == winner) continue;
            removeCard(e.getValue());
            it.remove();
        }
        if (winner >= 0) pos = winner;
        bar.name(result.rarity().display());
        startReveal();
        sound(Sound.ITEM_BOOK_PAGE_TURN, 1f, 1.2f);
    }

    private void finish() {
        if (done) return;
        done = true;
        stop();
        cleanup();
        manager.finished(player);
        plugin.powers().setRolling(player, false);
        if (player.isOnline()) Reveal.play(plugin, player, result, true);
    }

    @Override
    public void stop() {
        try {
            cancel();
        } catch (IllegalStateException ignored) {
            // not scheduled
        }
    }

    @Override
    public void cleanup() {
        for (Display d : scene) dsp.remove(d);
        scene.clear();
        shown.clear();
        names.clear();
        letters.clear();
        letterText.clear();
        bulbs.clear();
        leverShaft = null;
        leverKnob = null;
        leverHub = null;
        hero = null;
        panel = null;
        frameTop = null;
        frameBottom = null;
        marker = null;
        arrowTop = null;
        arrowBottom = null;
        plate = null;
        banner = null;
        if (bar != null) player.hideBossBar(bar);
        if (skyChanged && player.isOnline()) {
            player.resetPlayerTime();
            player.resetPlayerWeather();
        }
        skyChanged = false;
    }

    // =====================================================================================
    //                              FIREWORKS OF LIGHT (roll.fireworks)
    // =====================================================================================

    /**
     * A firework of light: a spark shoots up from the ground beside the scene and bursts into a ball, a ring or a willow
     * in the colours of t. Display entities like every other effect, not a real rocket, so it can't hurt anyone. Left
     * out under a low ceiling. k picks the side (they take turns left and right) and the burst.
     */
    private void firework(int k, Theme t) {
        if (!fireworks || base == null) return;
        double top = Math.min(ceiling - 0.4, 6.2);
        if (top < 3.4) return;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double across = (k % 2 == 0 ? 1 : -1) * rnd.nextDouble(1.8, 4.2);
        Location at = base.clone().add(side.clone().multiply(across)).add(ahead.clone().multiply(rnd.nextDouble(0.1, behind)))
                .add(0, rnd.nextDouble(Math.max(3.0, top - 2.2), top), 0);
        Location from = new Location(at.getWorld(), at.getX(), base.getY() + 0.2, at.getZ());
        int rise = 7 + rnd.nextInt(4);
        TextDisplay rocket = own(dsp.roundOrb(from, Color.WHITE, 0.9f, 255, rise + 1));
        dsp.glide(rocket, at, rise, 1);
        dsp.spark(from, at, t.accent(), 230, 0.12f, rise);
        soundAt(from, Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 0.9f, 0.9f + rnd.nextFloat() * 0.3f);
        int kind = k % 3;
        afterTicks(rise + 1L, () -> burstFirework(at, t, kind));
    }

    /** The burst: a ball of light, a ring that faces the player, or a willow of light that spreads out and falls. */
    private void burstFirework(Location at, Theme t, int kind) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        dsp.flash(at, Color.WHITE, 1.4f, 4);
        dsp.flash(at, t.primary(), 2.6f, 8);
        double size = 1.5 + rnd.nextDouble(0.7);
        int n = 16;
        switch (kind) {
            case 0 -> dsp.burst(at, t, n + 2, size, 12);
            case 1 -> {
                double turn = rnd.nextDouble(TAU);
                for (int i = 0; i < n; i++) {
                    double a = turn + i * TAU / n;
                    Location to = at.clone().add(side.clone().multiply(Math.cos(a) * size)).add(0, Math.sin(a) * size, 0);
                    dsp.spark(at, to, i % 2 == 0 ? t.primary() : t.accent(), 240, 0.17f, 11);
                }
                TextDisplay ring = own(dsp.roundRing(at, t.accent(), 0.5f, 230, 10));
                dsp.animate(ring, Displays.roundTf((float) (size * 2 / 0.2)), 6, 1);
            }
            default -> {
                for (int i = 0; i < n; i++) {
                    double a = i * TAU / n;
                    double spread = size * (0.6 + rnd.nextDouble(0.3));
                    Location to = at.clone().add(side.clone().multiply(Math.cos(a) * spread))
                            .add(ahead.clone().multiply(Math.sin(a) * spread * 0.6)).add(0, -1.0 - rnd.nextDouble(1.0), 0);
                    Color c = i % 3 == 0 ? Color.WHITE : (i % 3 == 1 ? t.primary() : t.accent());
                    dsp.spark(at, to, c, 230, 0.14f, 16 + rnd.nextInt(5));
                }
            }
        }
        soundAt(at, kind == 0 ? Sound.ENTITY_FIREWORK_ROCKET_LARGE_BLAST : Sound.ENTITY_FIREWORK_ROCKET_BLAST, 1f,
                0.9f + rnd.nextFloat() * 0.2f);
        // and it crackles
        afterTicks(9L, () -> {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            for (int i = 0; i < 4; i++) {
                Location glint = at.clone().add(r.nextDouble(-1.4, 1.4), r.nextDouble(-1.2, 0.8), r.nextDouble(-1.4, 1.4));
                dsp.sprite(glint, Color.WHITE, 240, 0.12f, 4);
            }
            soundAt(at, Sound.ENTITY_FIREWORK_ROCKET_TWINKLE, 0.8f, 1.0f + r.nextFloat() * 0.3f);
        });
    }

    // =====================================================================================
    //                                       HELPERS
    // =====================================================================================

    /** Remembers a display so cleanup always removes it (null when the server was too crowded to make it). */
    private <T extends Display> T own(T d) {
        if (d != null) scene.add(d);
        return d;
    }

    private void shrinkAway(Display d, int ticks) {
        dsp.animate(d, scaleTf(0.01f), ticks, 1);
        removeLater(d, ticks + 2);
    }

    private void removeLater(Display d, int ticks) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> dsp.remove(d), Math.max(1, ticks));
    }

    private void sound(Sound s, float volume, float pitch) {
        Sounds.playTo(player, s, volume, pitch);
    }

    /** A sound that comes from a place in the scene (a firework going up or bursting). Only this player hears it. */
    private void soundAt(Location at, Sound s, float volume, float pitch) {
        Sounds.playTo(player, at, s, volume, pitch);
    }

    /** Runs a later step of the roll in this many ticks, unless the roll is over by then. */
    private void afterTicks(long ticks, Runnable step) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!done && player.isOnline()) step.run();
        }, Math.max(1L, ticks));
    }

    /** The major scale from F#3 (note-block pitch 0.5) up: degree 7 is pitch 1.0 and 14 is 2.0, as high as a sound goes. */
    private static float note(int degree) {
        int d = Math.max(0, Math.min(14, degree));
        int semitones = 12 * (d / 7) + MAJOR[d % 7];
        return (float) (0.5 * Math.pow(2, semitones / 12.0));
    }

    /** A little fanfare going up (do mi sol do...), two ticks a note, that always ends on the high do. */
    private void fanfare(Sound instrument, int count, float volume) {
        int notes = Math.max(1, Math.min(count, ARPEGGIO.length));
        int first = ARPEGGIO.length - notes;
        for (int i = 0; i < notes; i++) {
            float pitch = note(ARPEGGIO[first + i]);
            if (i == 0) sound(instrument, volume, pitch);
            else afterTicks(2L * i, () -> sound(instrument, volume, pitch));
        }
    }

    /** do, mi and sol at once: a major chord. */
    private void chord(Sound instrument, float volume) {
        sound(instrument, volume, note(7));
        sound(instrument, volume, note(9));
        sound(instrument, volume, note(11));
    }

    private void actionBar(Component c) {
        player.sendActionBar(c);
        quietUntil = age + 40;
    }

    /** Players close by see how rare the power is. */
    private void notifyNearby(Rarity r) {
        Component msg = Component.text("✦ " + player.getName() + "'s reel landed on ", NamedTextColor.GRAY).append(r.display());
        for (Player o : player.getWorld().getPlayers()) {
            if (o.equals(player) || o.getLocation().distanceSquared(player.getLocation()) > 48 * 48) continue;
            o.sendActionBar(msg);
        }
    }

    /** "1 in 13": the chance of rolling this rarity right now ("" if it can't be rolled). */
    private String oneIn(Rarity r) {
        double c = 0;
        for (Power p : Power.values()) {
            if (p.rarity() == r) c += plugin.powers().chance(p);
        }
        if (c <= 0) return "";
        return "1 in " + String.format(Locale.US, "%,d", Math.max(1L, Math.round(1 / c)));
    }

    private static Color rarityColor(Rarity r) {
        return Color.fromRGB(r.color().value());
    }

    private static Color argb(int alpha, Color c) {
        return Color.fromARGB(Math.max(0, Math.min(255, alpha)), c.getRed(), c.getGreen(), c.getBlue());
    }

    private static BossBar.Color barColor(Rarity r) {
        return switch (r) {
            case COMMON -> BossBar.Color.WHITE;
            case RARE -> BossBar.Color.BLUE;
            case EPIC -> BossBar.Color.PURPLE;
            case LEGENDARY -> BossBar.Color.YELLOW;
            case MYTHIC -> BossBar.Color.RED;
            case SECRET -> BossBar.Color.PINK;
        };
    }

    private static Transformation scaleTf(float s) {
        return new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(s, s, s), new Quaternionf());
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** A colour light enough to read on the dark scene (a dark one is mixed with white). */
    private static TextColor readable(Color c) {
        int rgb = c.asRGB();
        double lum = (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF)) / 255.0;
        return TextColor.color(lum >= 0.45 ? rgb : mix(rgb, 0xFFFFFF, 0.5));
    }

    /** a mixed toward b by f (0 = a, 1 = b). */
    private static TextColor mixColor(TextColor a, TextColor b, double f) {
        return TextColor.color(mix(a.value(), b.value(), f));
    }

    /** a mixed toward b by t (0 = a, 1 = b), as RGB. */
    private static int mix(int a, int b, double t) {
        int r = (int) Math.round(((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int g = (int) Math.round(((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int bl = (int) Math.round((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return (r << 16) | (g << 8) | bl;
    }

    private static Component nameFor(Power p) {
        return Component.text()
                .append(Heads.icon(p))
                .append(Component.text(" "))
                .append(p.title())
                .append(Component.newline())
                .append(p.rarity().display())
                .build();
    }
}
