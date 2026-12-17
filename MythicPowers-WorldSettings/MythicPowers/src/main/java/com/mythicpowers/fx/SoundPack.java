package com.mythicpowers.fx;

import com.mythicpowers.MythicPowers;
import com.mythicpowers.util.Clients;
import com.mythicpowers.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * MythicPowers' own sounds (1.41.0): the resource pack with every sound the plugin plays. The sounds are made from
 * scratch while the jar is built (sounds/generate-sounds.js) and the pack is kept inside the jar. It is sent to players
 * when they join, and their game asks them once (sounds.prompt). Where they download it from is sounds.pack-host:
 * <ul>
 *     <li>auto: the GitHub Releases page this jar came from, if the very same pack is there (checked at every start),
 *     otherwise this server, like self</li>
 *     <li>github: that Releases page, without checking</li>
 *     <li>self: a tiny web server inside the plugin, on sounds.port</li>
 *     <li>url: the owner's own link (sounds.url)</li>
 * </ul>
 * Sounds asks this class who has the pack: they hear MythicPowers' sounds, and everyone else Minecraft's (or nothing,
 * sounds.fallback).
 * <p>
 * sounds.required (on by default): every player must take the pack, and saying no sends them back to the server list.
 * The game may also send players back when a required pack can't be downloaded, so a broken download (a private
 * repository and a closed port) would lock everyone out: the pack is only required once it is known to work from where
 * it is sent (the plugin found it on GitHub itself, or a player got it). Until then it is offered like an optional one.
 */
public final class SoundPack implements Listener {

    private static final UUID PACK_ID = UUID.nameUUIDFromBytes("mythicpowers:sounds".getBytes(StandardCharsets.UTF_8));
    /** The pack's file: in the jar (sounds/), on the GitHub Releases page and in plugins/MythicPowers. */
    private static final String ZIP = "MythicPowers-Resource-Pack.zip";
    /** The same sounds for Bedrock players, who join through Geyser and can't use Java packs (Geyser sends them this). */
    private static final String MCPACK = "MythicPowers-Resource-Pack.mcpack";
    private static final String DEFAULT_PROMPT = "MythicPowers Resource Pack: every power's own sounds (about 2 MB).";

    /** The sound settings in config.yml (sounds:). */
    private record Settings(boolean enabled, String host, int port, String address, String url, String prompt,
                            boolean required, boolean vanilla, String bedrock) {

        static Settings read(FileConfiguration c) {
            String host = c.getString("sounds.pack-host", "auto").trim().toLowerCase(Locale.ROOT);
            if (!List.of("auto", "github", "self", "url").contains(host)) host = "auto";
            int port = c.getInt("sounds.port", 8164);
            if (port < 1 || port > 65535) port = 8164;
            String bedrock = c.getString("sounds.bedrock", "auto").trim().toLowerCase(Locale.ROOT);
            if (!List.of("auto", "on", "off").contains(bedrock)) bedrock = "auto";
            return new Settings(c.getBoolean("sounds.enabled", true), host, port,
                    c.getString("sounds.address", "").trim(), c.getString("sounds.url", "").trim(),
                    c.getString("sounds.prompt", DEFAULT_PROMPT), c.getBoolean("sounds.required", true),
                    !"none".equalsIgnoreCase(c.getString("sounds.fallback", "vanilla").trim()), bedrock);
        }
    }

    private final MythicPowers plugin;
    /** Players who have the pack loaded right now. */
    private final Set<UUID> loaded = ConcurrentHashMap.newKeySet();
    /** Players told this time that they said no to the pack (told once until they rejoin). */
    private final Set<UUID> toldNo = ConcurrentHashMap.newKeySet();
    /** Players who were sent the pack as required: saying no sends them back to the server list. */
    private final Set<UUID> requiredFor = ConcurrentHashMap.newKeySet();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    /** A Minecraft sound -> MythicPowers' own one ("" = the pack has none for it). */
    private final Map<Sound, String> keys = new ConcurrentHashMap<>();

    // what the jar holds: read once
    private boolean read;
    private byte[] zip;
    /** The Bedrock pack (null in a jar built without it). */
    private byte[] mcpack;
    /** Bedrock players hear MythicPowers' sounds: Geyser has the Bedrock pack in use (or sounds.bedrock: on). */
    private volatile boolean bedrockReady;
    /** For /power sounds: how Bedrock players get the sounds, or why they don't. */
    private volatile String bedrockSource = "";
    /**
     * Geyser's packs folder had no MythicPowers pack when the server started, and one was put there since: Geyser only
     * reads that folder when it starts, so it sends the pack after the next restart.
     */
    private boolean bedrockWritten;
    private byte[] sha1;
    private String checksum = "";
    private Set<String> names = Set.of();
    private String github = "";

    private Settings settings;
    /** Where the pack is sent from right now (null = nowhere yet), with its checksum (null = not checked). */
    private volatile String url;
    private volatile byte[] hash;
    /** self: every player gets the address they joined with (or sounds.address). */
    private volatile boolean fromHere;
    /** The pack is known to work from where it is sent now (found on GitHub, or a player got it), so it may be required. */
    private volatile boolean proven;
    /** For /power sounds: where players download it from. */
    private volatile String source = "nowhere yet";
    private AutoCloseable host;
    /** Counts starts and stops, so a GitHub check still running from before a reload changes nothing. */
    private int run;

    public SoundPack(MythicPowers plugin) {
        this.plugin = plugin;
        Sounds.use(this);
    }

    // ------------------------------------------------------------------ what Sounds asks

    /** True while MythicPowers' own sounds are on and this jar has them (sounds.enabled). */
    public boolean active() {
        Settings s = settings;
        return s != null && s.enabled() && zip != null;
    }

    /** True if the player can hear MythicPowers' sounds: the Java pack is loaded, or on Bedrock Geyser has its pack. */
    public boolean has(Player p) {
        if (bedrock(p)) return bedrockSounds();
        return loaded.contains(p.getUniqueId());
    }

    /** True for a player on Bedrock Edition (joined through Geyser): see Clients. */
    public boolean bedrock(Player p) {
        return Clients.bedrock(p);
    }

    /** True while Bedrock players hear MythicPowers' sounds (Geyser sends them the Bedrock pack). */
    public boolean bedrockSounds() {
        return active() && bedrockReady;
    }

    /**
     * The name a Bedrock player's sound is played by. Geyser hands a sound it doesn't know to Bedrock by its name, minus
     * a "minecraft:" in front, so mythicpowers:block.beacon.activate is played as mythicpowers.block.beacon.activate:
     * no colon, the way Bedrock names its own sounds, and the name the Bedrock pack defines.
     */
    static String bedrockName(String key) {
        return key.replace(':', '.');
    }

    /** True if players without the pack hear Minecraft's sounds (sounds.fallback: vanilla), false for nothing. */
    public boolean fallbackVanilla() {
        Settings s = settings;
        return s == null || s.vanilla();
    }

    /** MythicPowers' own sound for a Minecraft one, like mythicpowers:block.beacon.activate, or null if it has none. */
    String custom(Sound sound) {
        String key = keys.computeIfAbsent(sound, s -> {
            String name = keyOf(s);
            return name != null && names.contains(name) ? "mythicpowers:" + name : "";
        });
        if (!key.isEmpty()) return key;
        String name = keyOf(sound);
        warnOnce("none:" + name, "MythicPowers has no sound of its own for " + name + " yet, so it plays Minecraft's.");
        return null;
    }

    private static String keyOf(Sound sound) {
        try {
            return sound.getKey().getKey();
        } catch (RuntimeException ex) {
            return String.valueOf(sound);
        }
    }

    // ------------------------------------------------------------------ starting and stopping

    /** Reads the pack out of the jar (once), then starts sending it the way sounds.pack-host says. */
    public void start() {
        readJar();
        settings = Settings.read(plugin.getConfig());
        int myRun = ++run;
        if (!settings.enabled()) {
            source = "nowhere: sounds.enabled is false";
            return;
        }
        if (zip == null) {
            source = "nowhere: this jar has no sounds";
            warnOnce("missing", "This MythicPowers jar was built without its own sounds, so players hear Minecraft's. "
                    + "The GitHub build file is an old one: replace .github/workflows/main.yml with the one in "
                    + "HOW-TO-BUILD.txt and build again.");
            return;
        }
        saveCopies();
        setUpBedrock();
        switch (settings.host()) {
            case "url" -> {
                if (settings.url().isEmpty()) {
                    source = "nowhere: sounds.url is empty";
                    warnOnce("url", "sounds.pack-host is url, but sounds.url is empty: upload plugins/MythicPowers/" + ZIP
                            + " somewhere and paste its download link there. Until then players hear Minecraft's sounds.");
                    return;
                }
                // whatever was uploaded is sent, unchecked: an older pack still works
                use(settings.url(), null, "your link (sounds.url)", false);
            }
            case "github" -> {
                if (github.isEmpty()) {
                    warnOnce("github", "sounds.pack-host is github, but this jar wasn't built on GitHub, so it doesn't "
                            + "know where its sounds are there. This server sends them itself instead (sounds.port).");
                    hostHere();
                } else {
                    use(github, sha1, "GitHub", false);
                }
            }
            case "self" -> hostHere();
            default -> {
                if (github.isEmpty()) hostHere();
                else checkGitHub(myRun);
            }
        }
    }

    /** Stops sending the pack (and the little web server). Players keep what they already have. */
    public void stop() {
        run++;
        url = null;
        hash = null;
        fromHere = false;
        proven = false;
        if (host != null) {
            try {
                host.close();
            } catch (Exception ignored) {
                // it's going away anyway
            }
            host = null;
        }
    }

    /**
     * After config.yml changed (/power reload, /power config): if a sound setting changed, the pack is sent again the
     * new way. Turning sounds.enabled off takes the pack away from everyone online.
     */
    public void reload() {
        Settings now = Settings.read(plugin.getConfig());
        if (now.equals(settings)) return;
        boolean wasOn = settings != null && settings.enabled();
        stop();
        if (wasOn && !now.enabled()) {
            for (Player p : Bukkit.getOnlinePlayers()) p.removeResourcePack(PACK_ID);
            loaded.clear();
        }
        start();
    }

    private void readJar() {
        if (read) return;
        read = true;
        byte[] pack = resource("sounds/" + ZIP);
        byte[] list = resource("sounds/sounds.txt");
        mcpack = resource("sounds/" + MCPACK);
        if (pack == null || list == null) return;
        try {
            sha1 = MessageDigest.getInstance("SHA-1").digest(pack);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Couldn't check MythicPowers' sound pack, so players hear Minecraft's sounds", ex);
            return;
        }
        zip = pack;
        checksum = HexFormat.of().formatHex(sha1);
        Set<String> found = new HashSet<>();
        for (String line : new String(list, StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isBlank()) found.add(line.trim());
        }
        names = Set.copyOf(found);
        byte[] about = resource("sounds/pack.properties");
        if (about != null) {
            Properties p = new Properties();
            try {
                p.load(new StringReader(new String(about, StandardCharsets.UTF_8)));
                github = p.getProperty("github-url", "").trim();
            } catch (IOException ignored) {
                // no GitHub link then
            }
        }
    }

    private byte[] resource(String name) {
        try (InputStream in = plugin.getResource(name)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException ex) {
            return null;
        }
    }

    /**
     * Copies of the packs in plugins/MythicPowers: the Java one to upload yourself (sounds.pack-host: url), the Bedrock
     * one to copy into Geyser's packs folder when Geyser runs somewhere else.
     */
    private void saveCopies() {
        File folder = plugin.getDataFolder();
        if (!folder.exists()) folder.mkdirs();
        save(new File(folder, ZIP), zip);
        if (mcpack != null) save(new File(folder, MCPACK), mcpack);
    }

    /** Writes the bytes to the file unless it holds them already. @return true if the file was (re)written */
    private boolean save(File file, byte[] bytes) {
        try {
            if (file.isFile() && file.length() == bytes.length && Arrays.equals(Files.readAllBytes(file.toPath()), bytes)) {
                return false;
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            Files.write(file.toPath(), bytes);
            return true;
        } catch (IOException ex) {
            plugin.getLogger().log(Level.FINE, "Couldn't save " + file, ex);
            return false;
        }
    }

    /**
     * Bedrock players (sounds.bedrock). auto: when Geyser runs on this server, the Bedrock pack goes into Geyser's packs
     * folder, and Geyser sends it to every Bedrock player who joins. Geyser reads that folder when it starts, so a pack
     * it hasn't read yet is only used after the next restart (or /geyser reload): until then Bedrock players hear
     * Minecraft's sounds instead of nothing. on: Geyser runs elsewhere and has the pack (copied there by hand).
     */
    private void setUpBedrock() {
        bedrockReady = false;
        String mode = settings.bedrock();
        if (mcpack == null) {
            bedrockSource = "Minecraft's sounds: this jar has no Bedrock pack";
            return;
        }
        if (mode.equals("off")) {
            bedrockSource = "Minecraft's sounds (sounds.bedrock: off)";
            return;
        }
        if (mode.equals("on")) {
            bedrockReady = true;
            bedrockSource = "MythicPowers' sounds, from the Bedrock pack in Geyser's packs folder (sounds.bedrock: on)";
            return;
        }
        Plugin geyser = Bukkit.getPluginManager().getPlugin("Geyser-Spigot");
        if (geyser == null) {
            bedrockSource = "Minecraft's sounds: Geyser isn't on this server. If it runs on your proxy, copy plugins/MythicPowers/"
                    + MCPACK + " into its packs folder and set sounds.bedrock: on";
            return;
        }
        File file = new File(new File(geyser.getDataFolder(), "packs"), MCPACK);
        // After an update the folder holds the pack of the version before: that is the one Geyser read when it started,
        // and it has the same sounds, so it is used until the next restart brings the new one. Only a very first copy has
        // to wait for Geyser's next start.
        boolean had = file.isFile();
        if (save(file, mcpack) && !had) bedrockWritten = true;
        if (!file.isFile()) {
            bedrockSource = "Minecraft's sounds: couldn't put the Bedrock pack in Geyser's packs folder";
            return;
        }
        bedrockReady = !bedrockWritten || !geyser.isEnabled();
        if (bedrockReady) {
            bedrockSource = "MythicPowers' sounds, sent to them by Geyser (" + MCPACK + " in its packs folder)";
        } else {
            bedrockSource = "Minecraft's sounds until the next restart (or /geyser reload): the Bedrock pack was just "
                    + "put in Geyser's packs folder";
            plugin.getLogger().info("Put MythicPowers' sounds for Bedrock players in Geyser's packs folder ("
                    + file.getPath() + "). Bedrock players get them after the next restart, or after /geyser reload.");
        }
    }

    /**
     * Sends players to this link from now on (hash null = the game checks nothing).
     * @param works true if the plugin downloaded the very same pack from there itself, so it may be required right away
     */
    private void use(String link, byte[] checkHash, String from, boolean works) {
        url = link;
        hash = checkHash;
        fromHere = false;
        proven = works;
        source = from;
        sendAll();
    }

    /** This server sends the pack itself, from a tiny web server on sounds.port. */
    private void hostHere() {
        int port = settings.port();
        try {
            byte[] bytes = zip;
            host = new PackHost(port, () -> bytes);
        } catch (Throwable t) {
            host = null;
            fromHere = false;
            source = "nowhere: port " + port + " couldn't be used";
            plugin.getLogger().warning("Couldn't send MythicPowers' sounds from port " + port + " (" + t.getMessage()
                    + "), so players hear Minecraft's sounds. Pick a free port in sounds.port, or see sounds.pack-host "
                    + "in config.yml.");
            return;
        }
        hash = sha1;
        fromHere = true;
        // nobody knows yet if players can reach the port: required only once a player got the pack
        proven = false;
        source = "this server (TCP port " + port + ")";
        plugin.getLogger().info("Sending players MythicPowers' sounds from port " + port + " (TCP). That port must be "
                + "open to players like the game port.");
        sendAll();
    }

    /**
     * auto: is the very same pack on the GitHub Releases page this jar came from? The GitHub build puts it there next
     * to the jar, but only for a public repository, and only once that build is done. Checked away from the main
     * thread; yes = players download it from GitHub, no = this server sends it itself.
     */
    private void checkGitHub(int myRun) {
        String link = github;
        byte[] expected = sha1;
        source = "nowhere yet: checking GitHub";
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String problem = null;
            try {
                HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(10)).build();
                HttpRequest request = HttpRequest.newBuilder(URI.create(link)).timeout(Duration.ofSeconds(60))
                        .header("User-Agent", "MythicPowers").GET().build();
                HttpResponse<byte[]> answer = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (answer.statusCode() != 200) {
                    problem = "GitHub answered " + answer.statusCode()
                            + (answer.statusCode() == 404 ? ": it isn't there yet, or the repository is private" : "");
                } else if (!Arrays.equals(MessageDigest.getInstance("SHA-1").digest(answer.body()), expected)) {
                    problem = "the pack there is from another build";
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                problem = "the check was stopped";
            } catch (Exception ex) {
                problem = ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : ": " + ex.getMessage());
            }
            String why = problem;
            if (!plugin.isEnabled()) return;
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (myRun != run || settings == null || !settings.enabled()) return;
                    if (why == null) {
                        plugin.getLogger().info("Players download MythicPowers' sounds from GitHub: " + link);
                        use(link, expected, "GitHub", true);
                    } else {
                        plugin.getLogger().info("MythicPowers' sounds aren't on GitHub (" + why + "), so this server sends "
                                + "them itself.");
                        hostHere();
                    }
                });
            } catch (RuntimeException ignored) {
                // the plugin was turned off meanwhile
            }
        });
    }

    // ------------------------------------------------------------------ sending it

    private void sendAll() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!has(p)) send(p);
        }
    }

    /**
     * Offers the pack to a player (their game asks them, unless they already have it).
     * @return false if it can't be sent right now (sounds off, or nowhere to send it from yet)
     */
    public boolean send(Player p) {
        Settings s = settings;
        if (s == null || !s.enabled() || zip == null) return false;
        // Bedrock can't use a Java pack (Geyser would only pretend to load it): they get the Bedrock pack from Geyser
        if (bedrock(p)) return false;
        String link;
        if (fromHere) {
            if (host == null) return false;
            String address = s.address();
            if (address.isEmpty()) {
                InetSocketAddress joined = p.getVirtualHost();
                address = joined != null ? joined.getHostString() : Bukkit.getIp();
            }
            address = cleanAddress(address);
            if (address.isEmpty()) {
                warnOnce("address", "Couldn't tell which address players use to join, so MythicPowers' sounds weren't sent. "
                        + "Set sounds.address in config.yml (your server's domain or IP).");
                return false;
            }
            link = "http://" + address + ":" + s.port() + "/MythicPowers-Resource-Pack-" + checksum.substring(0, 8) + ".zip";
        } else {
            link = url;
            if (link == null) return false;
        }
        // required only once the pack is known to work, so a broken download can't lock everyone out
        boolean required = s.required() && proven;
        if (required) requiredFor.add(p.getUniqueId());
        else requiredFor.remove(p.getUniqueId());
        p.addResourcePack(PACK_ID, link, hash, s.prompt(), required);
        return true;
    }

    /** "play.example.com." -> "play.example.com"; IPv6 gets brackets; a Forge client's extra text is cut off. */
    private static String cleanAddress(String address) {
        if (address == null) return "";
        String a = address.trim();
        int zero = a.indexOf('\0');
        if (zero >= 0) a = a.substring(0, zero);
        while (a.endsWith(".")) a = a.substring(0, a.length() - 1);
        if (a.contains(":") && !a.startsWith("[")) a = "[" + a + "]";
        return a;
    }

    private void warnOnce(String key, String message) {
        if (warned.add(key)) plugin.getLogger().warning(message);
    }

    /** For /power sounds: how the pack is sent and who has it. */
    public List<String> status() {
        List<String> out = new ArrayList<>();
        Settings s = settings;
        if (s == null || !s.enabled()) {
            out.add("MythicPowers' own sounds are off (sounds.enabled: false): everyone hears Minecraft's sounds.");
            return out;
        }
        if (zip == null) {
            out.add("This jar was built without MythicPowers' sounds, so everyone hears Minecraft's. Replace "
                    + ".github/workflows/main.yml with the one in HOW-TO-BUILD.txt and build again.");
            return out;
        }
        out.add("Sound pack: " + names.size() + " sounds, " + String.format(Locale.US, "%.1f", zip.length / 1048576.0)
                + " MB, sent from " + source + ".");
        int have = 0, online = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            online++;
            if (has(p)) have++;
        }
        out.add(have + " of " + online + " players online have it. The others hear "
                + (s.vanilla() ? "Minecraft's sounds" : "nothing") + " (sounds.fallback).");
        if (s.required()) {
            out.add(proven ? "Every player must take it (sounds.required): saying no sends them back to the server list."
                    : "It becomes required (sounds.required) once a player has downloaded it, so a broken download "
                    + "can't lock everyone out. Until then players may say no.");
        }
        out.add("Bedrock players (Geyser) hear " + bedrockSource + ".");
        return out;
    }

    // ------------------------------------------------------------------ players

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        loaded.remove(p.getUniqueId());
        toldNo.remove(p.getUniqueId());
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (p.isOnline()) send(p);
        }, 20L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        loaded.remove(e.getPlayer().getUniqueId());
        toldNo.remove(e.getPlayer().getUniqueId());
        requiredFor.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onStatus(PlayerResourcePackStatusEvent e) {
        if (!PACK_ID.equals(e.getID())) return;
        Player p = e.getPlayer();
        switch (e.getStatus()) {
            case SUCCESSFULLY_LOADED -> {
                loaded.add(p.getUniqueId());
                if (!proven) {
                    proven = true;
                    Settings s = settings;
                    if (s != null && s.required()) {
                        plugin.getLogger().info(p.getName() + " got MythicPowers' sounds from " + source + ", so they work: "
                                + "from now on every player must take them (sounds.required).");
                    }
                }
            }
            case FAILED_DOWNLOAD, INVALID_URL -> {
                loaded.remove(p.getUniqueId());
                if (proven) {
                    // it worked before, but not now: optional again until a player gets it, so nobody is locked out
                    proven = false;
                    Settings s = settings;
                    if (s != null && s.required()) {
                        plugin.getLogger().warning("MythicPowers' sounds couldn't be downloaded by " + p.getName()
                                + ", so they aren't required for now (they are again once a player gets them).");
                    }
                }
                if (fromHere) {
                    warnOnce("download", p.getName() + " couldn't download MythicPowers' sounds from this server. TCP port "
                            + (settings == null ? 8164 : settings.port()) + " must be open to players (like the game port). "
                            + "If your host can't open ports, see sounds.pack-host in config.yml.");
                } else {
                    warnOnce("download-link", p.getName() + " couldn't download MythicPowers' sounds from " + source
                            + " (" + url + "), so they hear Minecraft's sounds.");
                }
            }
            case DECLINED -> {
                loaded.remove(p.getUniqueId());
                if (requiredFor.contains(p.getUniqueId())) {
                    // the game sends them back to the server list by itself; this is for games that don't
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (p.isOnline()) {
                            p.kick(Component.text("This server needs MythicPowers' sounds. Join again and say yes to "
                                    + "the resource pack. If your game doesn't ask: in your server list, click this "
                                    + "server, Edit, and set Server Resource Packs to Prompt.", NamedTextColor.RED));
                        }
                    });
                } else if (toldNo.add(p.getUniqueId())) {
                    p.sendMessage(Text.msg("You said no to MythicPowers' sounds, so you hear Minecraft's. "
                            + "Type /power sounds to get them after all.", NamedTextColor.GRAY));
                }
            }
            case FAILED_RELOAD, DISCARDED -> loaded.remove(p.getUniqueId());
            default -> {
            }
        }
    }
}
