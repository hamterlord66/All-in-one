package me.you.staffcore;

// Assumption: "1.21.11" means Paper 1.21.1 or newer in the 1.21.x line; this plugin targets Paper API and Java 21.
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.model.user.User;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.StringUtil;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class StaffCorePlugin extends JavaPlugin implements Listener, CommandExecutor {
    private static final DateTimeFormatter AUDIT_TIME = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC);
    private final PermissionService permissions = new PermissionService(this);
    private final ConcurrentHashMap<UUID, ConfirmRequest> confirms = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AuthRequest> auths = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> requesterAuths = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastConfirmAt = new ConcurrentHashMap<>();
    private final Set<UUID> vanished = ConcurrentHashMap.newKeySet();
    private final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Long> mutes = new ConcurrentHashMap<>();
    private final File dataDirectory = getDataFolder();
    private YamlConfiguration strikes;
    private YamlConfiguration bans;
    private YamlConfiguration warnings;
    private YamlConfiguration demotions;
    private YamlConfiguration spawn;
    private YamlConfiguration messages;
    private YamlConfiguration rules;
    private boolean locked;
    private BukkitTask expiryTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        saveResourceIfMissing("messages.yml");
        saveResourceIfMissing("rules.yml");
        saveResourceIfMissing("spawn.yml");
        try {
            reloadPluginFiles();
        } catch (IOException | InvalidConfigurationException exception) {
            getLogger().log(java.util.logging.Level.SEVERE, "Could not load plugin configuration.", exception);
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        loadStores();

        if (Bukkit.getPluginManager().getPlugin("LuckPerms") != null) {
            try {
                LuckPerms luckPerms = LuckPermsProvider.get();
                permissions.setLuckPerms(luckPerms);
            } catch (IllegalStateException exception) {
                getLogger().severe("LuckPerms is installed but its API is unavailable: " + exception.getMessage());
            }
        }
        if (!permissions.isAvailable() && !getConfig().getBoolean("allow-no-luckperms", false)) {
            getLogger().severe("LuckPerms is required. Install LuckPerms or set allow-no-luckperms: true.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        if (!permissions.isAvailable()) {
            getLogger().warning("LuckPerms is unavailable; only member utilities and console commands are enabled.");
        }
        for (String name : getDescription().getCommands().keySet()) {
            PluginCommand command = getCommand(name);
            if (command != null) {
                command.setExecutor(this);
            }
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        expiryTask = Bukkit.getScheduler().runTaskTimer(this, this::expireRequests, 20L, 20L);
        getLogger().info("StaffCoreAll enabled.");
    }

    @Override
    public void onDisable() {
        if (expiryTask != null) {
            expiryTask.cancel();
        }
        saveAllStores();
    }

    private void saveResourceIfMissing(String name) {
        if (!new File(dataDirectory, name).exists()) {
            saveResource(name, false);
        }
    }

    private void reloadPluginFiles() throws IOException, InvalidConfigurationException {
        loadStrictYaml("config.yml");
        YamlConfiguration newMessages = loadStrictYaml("messages.yml");
        YamlConfiguration newRules = loadStrictYaml("rules.yml");
        YamlConfiguration newSpawn = loadStrictYaml("spawn.yml");
        reloadConfig();
        messages = newMessages;
        rules = newRules;
        spawn = newSpawn;
    }

    private YamlConfiguration loadStrictYaml(String name) throws IOException, InvalidConfigurationException {
        File file = new File(dataDirectory, name);
        if (!file.isFile()) {
            throw new IOException("Missing configuration file " + name);
        }
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        return yaml;
    }

    private void loadStores() {
        strikes = loadYaml("strikes.yml");
        bans = loadYaml("bans.yml");
        warnings = loadYaml("warnings.yml");
        demotions = loadYaml("demotion-log.yml");
        YamlConfiguration muteStore = loadYaml("mutes.yml");
        long now = System.currentTimeMillis();
        for (String key : muteStore.getKeys(false)) {
            long expires = muteStore.getLong(key);
            if (expires > now) {
                mutes.put(UUID.fromString(key), expires);
            }
        }
    }

    private YamlConfiguration loadYaml(String name) {
        File file = new File(dataDirectory, name);
        if (!file.exists()) {
            try {
                if (!file.createNewFile()) {
                    getLogger().warning("Could not create " + name);
                }
            } catch (IOException exception) {
                getLogger().severe("Could not create " + name + ": " + exception.getMessage());
            }
        }
        return YamlConfiguration.loadConfiguration(file);
    }

    private void saveAllStores() {
        if (strikes != null) {
            saveYaml(strikes, "strikes.yml");
        }
        if (bans != null) {
            saveYaml(bans, "bans.yml");
        }
        if (warnings != null) {
            saveYaml(warnings, "warnings.yml");
        }
        if (demotions != null) {
            saveYaml(demotions, "demotion-log.yml");
        }
        if (spawn != null) {
            saveYaml(spawn, "spawn.yml");
        }
        YamlConfiguration muteStore = new YamlConfiguration();
        synchronized (mutes) {
            mutes.forEach((uuid, expires) -> {
                if (expires > System.currentTimeMillis()) {
                    muteStore.set(uuid.toString(), expires);
                }
            });
        }
        saveYaml(muteStore, "mutes.yml");
    }

    private void saveYaml(YamlConfiguration yaml, String name) {
        try {
            yaml.save(new File(dataDirectory, name));
        } catch (IOException exception) {
            getLogger().severe("Could not save " + name + ": " + exception.getMessage());
        }
    }

    private String message(String key, Map<String, String> replacements) {
        String text = messages.getString(key, "&cMissing message: " + key);
        for (Map.Entry<String, String> replacement : replacements.entrySet()) {
            text = text.replace("%" + replacement.getKey() + "%", replacement.getValue());
        }
        return ChatColor.translateAlternateColorCodes('&', text);
    }

    private String message(String key) {
        return message(key, Collections.emptyMap());
    }

    private void tell(CommandSender sender, String key) {
        sender.sendMessage(message("prefix", Map.of()) + message(key));
    }

    private void tell(CommandSender sender, String key, Map<String, String> values) {
        sender.sendMessage(message("prefix", Map.of()) + message(key, values));
    }

    private boolean requireTier(CommandSender sender, Tier minimum) {
        if (sender instanceof Player && !permissions.isAvailable()) {
            if (minimum == Tier.MEMBER) {
                return true;
            }
            tell(sender, "not-available");
            return false;
        }
        if (permissions.hasBypass(sender) || permissions.tier(sender).atLeast(minimum)) {
            return true;
        }
        if (minimum == Tier.MEMBER) {
            return true;
        }
        tell(sender, "unknown-command");
        return false;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (locked && !permissions.hasBypass(sender) && permissions.tier(sender) != Tier.OWNER) {
            tell(sender, "locked");
            return true;
        }
        if (name.equals("confirm")) {
            return confirm(sender, args);
        }
        if (name.equals("authorize")) {
            return authorize(sender, args);
        }
        try {
            return executeCommand(sender, name, args);
        } catch (IllegalArgumentException exception) {
            sender.sendMessage(message("prefix", Map.of()) + ChatColor.RED + exception.getMessage());
            return true;
        } catch (Exception exception) {
            getLogger().severe("Command /" + name + " failed: " + exception.getMessage());
            sender.sendMessage(message("prefix", Map.of()) + ChatColor.RED + "The action failed. Check the server log.");
            return true;
        }
    }

    private boolean executeCommand(CommandSender sender, String name, String[] args) {
        return switch (name) {
            case "spawn" -> spawn(sender);
            case "setspawn" -> setSpawn(sender);
            case "rules" -> rules(sender, args);
            case "help" -> help(sender);
            case "msg" -> privateMessage(sender, args);
            case "report" -> report(sender, args);
            case "list" -> playerList(sender);
            case "kick" -> kick(sender, args);
            case "mute" -> mute(sender, args);
            case "unmute" -> unmute(sender, args);
            case "warn" -> warn(sender, args);
            case "warnings" -> warnings(sender, args);
            case "clearchat" -> clearChat(sender);
            case "vanish" -> vanish(sender);
            case "unvanish" -> unvanish(sender);
            case "freeze" -> freeze(sender, args, true);
            case "unfreeze" -> freeze(sender, args, false);
            case "tp" -> teleport(sender, args, false);
            case "tphere" -> teleport(sender, args, true);
            case "seen" -> seen(sender, args);
            case "ban" -> ban(sender, args, false);
            case "tempban" -> ban(sender, args, true);
            case "unban" -> unban(sender, args);
            case "banlist" -> banList(sender);
            case "strike" -> strike(sender, args);
            case "strikes" -> showStrikes(sender, args);
            case "removestrike" -> removeStrike(sender, args);
            case "staffchat" -> staffChat(sender, args);
            case "broadcast" -> broadcast(sender, args);
            case "staffcore" -> staffCore(sender, args);
            default -> false;
        };
    }

    private boolean spawn(CommandSender sender) {
        if (!requireTier(sender, Tier.MEMBER)) {
            return true;
        }
        if (!(sender instanceof Player player)) {
            tell(sender, "player-only");
            return true;
        }
        Location location = getSpawn();
        if (location == null) {
            player.teleport(Bukkit.getWorlds().getFirst().getSpawnLocation());
        } else {
            player.teleport(location);
        }
        tell(sender, "action-complete");
        return true;
    }

    private boolean setSpawn(CommandSender sender) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (!(sender instanceof Player player)) {
            tell(sender, "player-only");
            return true;
        }
        Location location = player.getLocation();
        requestAction(sender, "/setspawn", false, () -> {
            spawn.set("world", location.getWorld().getName());
            spawn.set("x", location.getX());
            spawn.set("y", location.getY());
            spawn.set("z", location.getZ());
            spawn.set("yaw", location.getYaw());
            spawn.set("pitch", location.getPitch());
            saveYaml(spawn, "spawn.yml");
            tell(sender, "action-complete");
            audit(sender, "server", "setspawn", "Updated spawn");
        });
        return true;
    }

    private Location getSpawn() {
        String worldName = spawn.getString("world");
        World world = worldName == null ? null : Bukkit.getWorld(worldName);
        if (world == null || !spawn.contains("x")) {
            return null;
        }
        return new Location(world, spawn.getDouble("x"), spawn.getDouble("y"), spawn.getDouble("z"),
                (float) spawn.getDouble("yaw"), (float) spawn.getDouble("pitch"));
    }

    private boolean rules(CommandSender sender, String[] args) {
        int page = 1;
        if (args.length > 1) {
            return usage(sender, "/rules [page]");
        }
        if (args.length == 1) {
            try {
                page = Integer.parseInt(args[0]);
            } catch (NumberFormatException ignored) {
                return usage(sender, "/rules [page]");
            }
        }
        List<String> pages = rules.getStringList("pages." + page);
        int total = rules.getConfigurationSection("pages") == null ? 0
                : rules.getConfigurationSection("pages").getKeys(false).size();
        if (pages.isEmpty()) {
            tell(sender, "no-rules");
            return true;
        }
        tell(sender, "rules-page", Map.of("page", Integer.toString(page), "pages", Integer.toString(total)));
        pages.forEach(line -> sender.sendMessage(ChatColor.translateAlternateColorCodes('&', line)));
        return true;
    }

    private boolean help(CommandSender sender) {
        Tier tier = permissions.tier(sender);
        tell(sender, "help-header");
        sender.sendMessage(ChatColor.YELLOW + "/spawn, /rules, /list, /msg, /report");
        if (tier.atLeast(Tier.ADMIN)) {
            sender.sendMessage(ChatColor.YELLOW + "/kick, /mute, /warn, /vanish, /freeze, /tp, /seen");
        }
        if (tier.atLeast(Tier.MANAGER)) {
            sender.sendMessage(ChatColor.YELLOW + "/ban, /tempban, /strike, /strikes, /setspawn, /staffchat");
        }
        if (tier.atLeast(Tier.OWNER)) {
            sender.sendMessage(ChatColor.YELLOW + "/staffcore reload|config|authcode|strikeclear|debug|lock");
        }
        return true;
    }

    private boolean privateMessage(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MEMBER)) {
            return true;
        }
        if (args.length < 2) {
            return usage(sender, "/msg <player> <message>");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        String text = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        target.sendMessage(ChatColor.GRAY + "[From " + sender.getName() + "] " + text);
        sender.sendMessage(ChatColor.GRAY + "[To " + target.getName() + "] " + text);
        return true;
    }

    private boolean report(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MEMBER)) {
            return true;
        }
        if (args.length < 2) {
            return usage(sender, "/report <player> <reason>");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        String reason = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        String report = message("report-received", Map.of("target", target.getName(), "reporter", sender.getName(), "reason", reason));
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (permissions.tier(online).atLeast(Tier.ADMIN)) {
                online.sendMessage(report);
            }
        }
        getLogger().info(ChatColor.stripColor(report));
        tell(sender, "action-complete");
        audit(sender, target.getName(), "report", reason);
        return true;
    }

    private boolean playerList(CommandSender sender) {
        if (!requireTier(sender, Tier.MEMBER)) {
            return true;
        }
        String names = Bukkit.getOnlinePlayers().stream().map(Player::getName).collect(Collectors.joining(", "));
        sender.sendMessage(ChatColor.YELLOW + "Online (" + Bukkit.getOnlinePlayers().size() + "): " + names);
        return true;
    }

    private boolean kick(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length < 1) {
            return usage(sender, "/kick <player> [reason]");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        String reason = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "Kicked by staff";
        requestAction(sender, "/kick " + String.join(" ", args), false, () -> {
            target.kickPlayer(ChatColor.RED + reason);
            audit(sender, target.getName(), "kick", reason);
            tell(sender, "action-complete");
        });
        return true;
    }

    private boolean mute(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length < 2) {
            return usage(sender, "/mute <player> <duration> [reason]");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        long duration = TimeParser.parseMillis(args[1]);
        String reason = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "Muted by staff";
        requestAction(sender, "/mute " + String.join(" ", args), false, () -> {
            mutes.put(target.getUniqueId(), System.currentTimeMillis() + duration);
            saveMutes();
            target.sendMessage(ChatColor.RED + "You have been muted: " + reason);
            tell(sender, "action-complete");
            audit(sender, target.getName(), "mute", reason);
        });
        return true;
    }

    private void saveMutes() {
        YamlConfiguration muteStore = new YamlConfiguration();
        mutes.forEach((uuid, expires) -> muteStore.set(uuid.toString(), expires));
        saveYaml(muteStore, "mutes.yml");
    }

    private boolean unmute(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, "/unmute <player>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        if (!mutes.containsKey(target.getUniqueId())) {
            tell(sender, "not-muted");
        } else {
            requestAction(sender, "/unmute " + target.getName(), false, () -> {
                mutes.remove(target.getUniqueId());
                saveMutes();
                tell(sender, "action-complete");
                audit(sender, target.getName(), "unmute", "");
            });
        }
        return true;
    }

    private boolean warn(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length < 2) {
            return usage(sender, "/warn <player> <reason>");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        String reason = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        requestAction(sender, "/warn " + String.join(" ", args), false, () -> {
            String key = target.getUniqueId().toString();
            List<Map<?, ?>> current = warnings.getMapList(key);
            List<Map<String, Object>> next = new ArrayList<>();
            for (Map<?, ?> item : current) {
                Map<String, Object> copy = new HashMap<>();
                item.forEach((k, v) -> copy.put(String.valueOf(k), v));
                next.add(copy);
            }
            next.add(Map.of("issuer", sender.getName(), "reason", reason, "time", System.currentTimeMillis()));
            warnings.set(key, next);
            saveYaml(warnings, "warnings.yml");
            target.sendMessage(ChatColor.RED + "You were warned: " + reason);
            tell(sender, "action-complete");
            audit(sender, target.getName(), "warn", reason);
        });
        return true;
    }

    private boolean warnings(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, "/warnings <player>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        List<Map<?, ?>> entries = warnings.getMapList(target.getUniqueId().toString());
        sender.sendMessage(ChatColor.YELLOW + "Warnings for " + target.getName() + " (" + entries.size() + "):");
        for (Map<?, ?> entry : entries) {
            sender.sendMessage(ChatColor.GRAY + "- " + entry.get("reason") + " by " + entry.get("issuer"));
        }
        return true;
    }

    private boolean clearChat(CommandSender sender) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        requestAction(sender, "/clearchat", false, () -> {
            for (int i = 0; i < 100; i++) {
                Bukkit.broadcastMessage(" ");
            }
            Bukkit.broadcastMessage(ChatColor.YELLOW + "Chat was cleared by staff.");
            audit(sender, "server", "clearchat", "");
            tell(sender, "action-complete");
        });
        return true;
    }

    private boolean vanish(CommandSender sender) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (!(sender instanceof Player player)) {
            tell(sender, "player-only");
            return true;
        }
        if (vanished.add(player.getUniqueId())) {
            for (Player other : Bukkit.getOnlinePlayers()) {
                if (other != player && !permissions.tier(other).atLeast(Tier.ADMIN)) {
                    other.hidePlayer(this, player);
                }
            }
            tell(sender, "action-complete");
            audit(sender, player.getName(), "vanish", "");
        } else {
            unvanish(sender);
        }
        return true;
    }

    private boolean unvanish(CommandSender sender) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (!(sender instanceof Player player)) {
            tell(sender, "player-only");
            return true;
        }
        vanished.remove(player.getUniqueId());
        for (Player other : Bukkit.getOnlinePlayers()) {
            other.showPlayer(this, player);
        }
        tell(sender, "action-complete");
        audit(sender, player.getName(), "unvanish", "");
        return true;
    }

    private boolean freeze(CommandSender sender, String[] args, boolean freezeTarget) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, (freezeTarget ? "/freeze" : "/unfreeze") + " <player>");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        if (freezeTarget == frozen.contains(target.getUniqueId())) {
            tell(sender, freezeTarget ? "already-frozen" : "not-frozen");
            return true;
        }
        requestAction(sender, (freezeTarget ? "/freeze " : "/unfreeze ") + target.getName(), false, () -> {
            if (freezeTarget) {
                frozen.add(target.getUniqueId());
                target.sendMessage(ChatColor.RED + "You have been frozen by staff.");
            } else {
                frozen.remove(target.getUniqueId());
                target.sendMessage(ChatColor.GREEN + "You have been unfrozen.");
            }
            tell(sender, "action-complete");
            audit(sender, target.getName(), freezeTarget ? "freeze" : "unfreeze", "");
        });
        return true;
    }

    private boolean teleport(CommandSender sender, String[] args, boolean bring) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (!(sender instanceof Player player)) {
            tell(sender, "player-only");
            return true;
        }
        if (args.length != 1) {
            return usage(sender, bring ? "/tphere <player>" : "/tp <player>");
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        requestAction(sender, (bring ? "/tphere " : "/tp ") + target.getName(), false, () -> {
            if (bring) {
                target.teleport(player.getLocation());
            } else {
                player.teleport(target.getLocation());
            }
            tell(sender, "action-complete");
            audit(sender, target.getName(), bring ? "tphere" : "tp", "");
        });
        return true;
    }

    private boolean seen(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.ADMIN)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, "/seen <player>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        String seen = target.getLastPlayed() == 0 ? "unknown" : Instant.ofEpochMilli(target.getLastPlayed()).toString();
        sender.sendMessage(ChatColor.YELLOW + target.getName() + " was last seen at " + seen + ".");
        return true;
    }

    private boolean ban(CommandSender sender, String[] args, boolean temporary) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length < (temporary ? 3 : 1)) {
            return usage(sender, temporary ? "/tempban <player> <duration> <reason>" : "/ban <player> [duration] [reason]");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null || target.getUniqueId() == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        int reasonIndex = 1;
        long expires = -1;
        if (temporary) {
            expires = System.currentTimeMillis() + TimeParser.parseMillis(args[1]);
            reasonIndex = 2;
        } else if (args.length > 1) {
            try {
                expires = System.currentTimeMillis() + TimeParser.parseMillis(args[1]);
                reasonIndex = 2;
            } catch (IllegalArgumentException ignored) {
                reasonIndex = 1;
            }
        }
        String reason = args.length > reasonIndex ? String.join(" ", Arrays.copyOfRange(args, reasonIndex, args.length)) : "Banned by staff";
        long banExpires = expires;
        String label = "/" + (temporary ? "tempban" : "ban") + " " + String.join(" ", args);
        boolean authorizationRequired = getConfig().getStringList("authorization-commands").contains(temporary ? "tempban" : "ban")
                && permissions.tier(sender) != Tier.OWNER && !(sender instanceof Player);
        if (sender instanceof Player && permissions.tier(sender) != Tier.OWNER) {
            authorizationRequired = getConfig().getStringList("authorization-commands")
                    .contains(temporary ? "tempban" : "ban");
        }
        requestAction(sender, label, authorizationRequired, () -> {
            String key = target.getUniqueId().toString();
            bans.set(key + ".name", target.getName());
            bans.set(key + ".reason", reason);
            bans.set(key + ".issuer", sender.getName());
            bans.set(key + ".expires", banExpires);
            saveYaml(bans, "bans.yml");
            Player online = Bukkit.getPlayer(target.getUniqueId());
            if (online != null) {
                online.kickPlayer(ChatColor.RED + "Banned: " + reason);
            }
            tell(sender, "action-complete");
            audit(sender, target.getName(), temporary ? "tempban" : "ban", reason);
        });
        return true;
    }

    private boolean unban(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, "/unban <player>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        if (!checkTarget(sender, target)) {
            return true;
        }
        requestAction(sender, "/unban " + target.getName(), false, () -> {
            bans.set(target.getUniqueId().toString(), null);
            saveYaml(bans, "bans.yml");
            tell(sender, "action-complete");
            audit(sender, target.getName(), "unban", "");
        });
        return true;
    }

    private boolean banList(CommandSender sender) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        Set<String> entries = bans.getKeys(false);
        if (entries.isEmpty()) {
            sender.sendMessage(ChatColor.YELLOW + "No active bans.");
            return true;
        }
        for (String key : entries) {
            String name = bans.getString(key + ".name", key);
            String reason = bans.getString(key + ".reason", "");
            long expires = bans.getLong(key + ".expires", -1);
            if (expires == -1 || expires > System.currentTimeMillis()) {
                sender.sendMessage(ChatColor.GRAY + "- " + name + ": " + reason);
            }
        }
        return true;
    }

    private boolean strike(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length < 2) {
            return usage(sender, "/strike <player> <reason>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null || !checkTarget(sender, target)) {
            return true;
        }
        String reason = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        requestAction(sender, "/strike " + String.join(" ", args), false, () -> addStrike(sender, target, reason));
        return true;
    }

    private void addStrike(CommandSender sender, OfflinePlayer target, String reason) {
        String key = target.getUniqueId().toString();
        ConfigurationSection section = strikes.getConfigurationSection(key);
        int nextId = section == null || section.getKeys(false).isEmpty()
                ? 1 : section.getKeys(false).stream().mapToInt(Integer::parseInt).max().orElse(0) + 1;
        strikes.set(key + "." + nextId + ".issuer", sender.getName());
        strikes.set(key + "." + nextId + ".reason", reason);
        strikes.set(key + "." + nextId + ".timestamp", System.currentTimeMillis());
        saveYaml(strikes, "strikes.yml");
        int count = strikes.getConfigurationSection(key).getKeys(false).size();
        tell(sender, "strike-added", Map.of("id", Integer.toString(nextId), "target", safeName(target)));
        audit(sender, safeName(target), "strike", reason);
        int threshold = Math.max(1, getConfig().getInt("strikes-until-demotion", 3));
        if (count >= threshold) {
            String notice = message("strike-demotion", Map.of("target", safeName(target), "count", Integer.toString(count)));
            Bukkit.getOnlinePlayers().stream().filter(player -> permissions.tier(player).atLeast(Tier.ADMIN))
                    .forEach(player -> player.sendMessage(notice));
            getLogger().warning(ChatColor.stripColor(notice));
            demote(target.getUniqueId(), safeName(target));
        }
    }

    private void demote(UUID target, String name) {
        LuckPerms luckPerms = getLuckPerms();
        if (luckPerms == null) {
            getLogger().warning("Cannot demote " + name + " without LuckPerms.");
            return;
        }
        List<String> staffGroups = List.of("owner", "coowner", "manager", "admin");
        luckPerms.getUserManager().modifyUser(target, user -> {
            user.data().clear(node -> node instanceof InheritanceNode inheritance
                    && staffGroups.stream().anyMatch(group -> sameGroup(inheritance.getGroupName(), group)));
            if (luckPerms.getGroupManager().getGroup("default") != null) {
                user.data().add(InheritanceNode.builder("default").build());
            }
        }).whenComplete((user, throwable) -> Bukkit.getScheduler().runTask(this, () -> {
            if (throwable != null) {
                getLogger().severe("Failed to demote " + name + ": " + throwable.getMessage());
                return;
            }
            demotions.set(target.toString() + "." + System.currentTimeMillis(), name);
            saveYaml(demotions, "demotion-log.yml");
            if (getConfig().getBoolean("reset-strikes-on-demotion", true)) {
                strikes.set(target.toString(), null);
                saveYaml(strikes, "strikes.yml");
            }
        }));
    }

    private boolean sameGroup(String first, String second) {
        return getConfig().getBoolean("case-insensitive-groups", false)
                ? first.equalsIgnoreCase(second) : first.equals(second);
    }

    private boolean showStrikes(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, "/strikes <player>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        ConfigurationSection section = strikes.getConfigurationSection(target.getUniqueId().toString());
        sender.sendMessage(ChatColor.YELLOW + "Strikes for " + safeName(target) + ":");
        if (section == null) {
            sender.sendMessage(ChatColor.GRAY + "None.");
            return true;
        }
        for (String id : section.getKeys(false)) {
            sender.sendMessage(ChatColor.GRAY + "#" + id + " " + section.getString(id + ".reason")
                    + " (by " + section.getString(id + ".issuer") + ")");
        }
        return true;
    }

    private boolean removeStrike(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length != 2) {
            return usage(sender, "/removestrike <player> <id>");
        }
        OfflinePlayer target = findOffline(args[0]);
        if (target == null || !checkTarget(sender, target)) {
            return true;
        }
        try {
            Integer.parseInt(args[1]);
        } catch (NumberFormatException exception) {
            return usage(sender, "/removestrike <player> <id>");
        }
        String key = target.getUniqueId().toString();
        if (!strikes.contains(key + "." + args[1])) {
            sender.sendMessage(ChatColor.RED + "Strike not found.");
            return true;
        }
        requestAction(sender, "/removestrike " + String.join(" ", args), false, () -> {
            strikes.set(key + "." + args[1], null);
            saveYaml(strikes, "strikes.yml");
            tell(sender, "action-complete");
            audit(sender, safeName(target), "removestrike", args[1]);
        });
        return true;
    }

    private boolean staffChat(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length == 0) {
            return usage(sender, "/staffchat <message>");
        }
        String text = ChatColor.GRAY + "[Staff] " + sender.getName() + ": "
                + String.join(" ", args);
        Bukkit.getOnlinePlayers().stream().filter(player -> permissions.tier(player).atLeast(Tier.ADMIN))
                .forEach(player -> player.sendMessage(text));
        getLogger().info(ChatColor.stripColor(text));
        audit(sender, "staff", "staffchat", String.join(" ", args));
        return true;
    }

    private boolean broadcast(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length == 0) {
            return usage(sender, "/broadcast <message>");
        }
        Bukkit.broadcastMessage(ChatColor.translateAlternateColorCodes('&', String.join(" ", args)));
        audit(sender, "all", "broadcast", String.join(" ", args));
        return true;
    }

    private boolean staffCore(CommandSender sender, String[] args) {
        if (args.length == 0) {
            tell(sender, "usage", Map.of("usage", "/staffcore <version|reload|config|authcode|strikeclear|debug|lock>"));
            return true;
        }
        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "version" -> {
                sender.sendMessage(ChatColor.YELLOW + "StaffCoreAll " + getDescription().getVersion());
                yield true;
            }
            case "reload" -> {
                if (!requireTier(sender, Tier.OWNER)) {
                    yield true;
                }
                try {
                    reloadPluginFiles();
                    tell(sender, "action-complete");
                    audit(sender, "plugin", "reload", "");
                } catch (IOException | InvalidConfigurationException exception) {
                    getLogger().log(java.util.logging.Level.SEVERE,
                            "Reload failed; previous settings remain active.", exception);
                    sender.sendMessage(message("prefix", Map.of()) + ChatColor.RED
                            + "Reload failed. Fix the reported YAML error and try again.");
                }
                yield true;
            }
            case "config" -> configEdit(sender, args);
            case "authcode" -> manualAuthCode(sender, args);
            case "strikeclear" -> clearStrikes(sender, args);
            case "debug" -> debug(sender);
            case "lock" -> toggleLock(sender);
            default -> {
                tell(sender, "unknown-command");
                yield true;
            }
        };
    }

    private boolean configEdit(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.OWNER)) {
            return true;
        }
        if (args.length < 3) {
            return usage(sender, "/staffcore config <key> <value>");
        }
        getConfig().set(args[1], String.join(" ", Arrays.copyOfRange(args, 2, args.length)));
        saveConfig();
        reloadConfig();
        tell(sender, "action-complete");
        audit(sender, "config", "config", args[1]);
        return true;
    }

    private boolean manualAuthCode(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.OWNER)) {
            return true;
        }
        if (args.length != 2) {
            return usage(sender, "/staffcore authcode <player>");
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        String code = CodeGenerator.authorizationCode();
        target.sendMessage(ChatColor.YELLOW + "StaffCore manual recovery code: " + code
                + " (inform an owner; this code does not authorize a pending action)");
        audit(sender, target.getName(), "authcode", "Manual code issued");
        tell(sender, "action-complete");
        return true;
    }

    private boolean clearStrikes(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.OWNER)) {
            return true;
        }
        if (args.length != 2) {
            return usage(sender, "/staffcore strikeclear <player>");
        }
        OfflinePlayer target = findOffline(args[1]);
        if (target == null) {
            tell(sender, "player-not-found");
            return true;
        }
        strikes.set(target.getUniqueId().toString(), null);
        saveYaml(strikes, "strikes.yml");
        tell(sender, "action-complete");
        audit(sender, safeName(target), "strikeclear", "");
        return true;
    }

    private boolean debug(CommandSender sender) {
        if (!requireTier(sender, Tier.OWNER)) {
            return true;
        }
        getLogger().info("debug: luckperms=" + permissions.isAvailable() + ", locked=" + locked
                + ", pendingConfirms=" + confirms.size() + ", pendingAuths=" + auths.size()
                + ", online=" + Bukkit.getOnlinePlayers().size() + ", strikes=" + strikes.getKeys(false).size());
        tell(sender, "action-complete");
        return true;
    }

    private boolean toggleLock(CommandSender sender) {
        if (!requireTier(sender, Tier.OWNER)) {
            return true;
        }
        locked = !locked;
        sender.sendMessage(ChatColor.YELLOW + "StaffCore is now " + (locked ? "locked." : "unlocked."));
        audit(sender, "plugin", "lock", Boolean.toString(locked));
        return true;
    }

    private boolean confirm(CommandSender sender, String[] args) {
        if (args.length == 0) {
            if (sender instanceof Player player) {
                confirms.remove(player.getUniqueId());
                tell(sender, "confirm-cancelled");
            } else {
                tell(sender, "confirm-none");
            }
            return true;
        }
        if (args.length != 1 || !(sender instanceof Player player)) {
            tell(sender, "confirm-invalid");
            return true;
        }
        ConfirmRequest request = confirms.get(player.getUniqueId());
        if (request == null) {
            tell(sender, "confirm-none");
            return true;
        }
        if (request.expiresAt < System.currentTimeMillis()) {
            confirms.remove(player.getUniqueId(), request);
            tell(sender, "confirm-expired");
            return true;
        }
        if (!request.code.equals(args[0])) {
            tell(sender, "confirm-invalid");
            return true;
        }
        if (!confirms.remove(player.getUniqueId(), request)) {
            tell(sender, "confirm-invalid");
            return true;
        }
        continueAction(sender, request.command, request.authorizationRequired, request.action);
        return true;
    }

    private void requestAction(CommandSender sender, String commandText, boolean authorizationRequired, Runnable action) {
        String root = commandText.replaceFirst("^/", "").split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        authorizationRequired |= getConfig().getStringList("authorization-commands").stream()
                .anyMatch(configured -> configured.equalsIgnoreCase(root));
        if (authorizationRequired && sender instanceof Player requester
                && requesterAuths.containsKey(requester.getUniqueId())) {
            tell(sender, "auth-pending");
            return;
        }
        if (sender instanceof Player player && getConfig().getBoolean("confirmation-required", true)) {
            long now = System.currentTimeMillis();
            long interval = TimeUnit.SECONDS.toMillis(Math.max(0, getConfig().getLong("confirm-rate-limit-seconds", 3)));
            Long previous = lastConfirmAt.get(player.getUniqueId());
            if (previous != null && now - previous < interval) {
                tell(sender, "confirm-rate-limit");
                return;
            }
            lastConfirmAt.put(player.getUniqueId(), now);
            ConfirmRequest previousRequest = confirms.put(player.getUniqueId(), new ConfirmRequest(
                    CodeGenerator.confirmationCode(), commandText, now + TimeUnit.SECONDS.toMillis(
                    Math.max(1, getConfig().getLong("confirm-timeout-seconds", 60))),
                    authorizationRequired, action));
            if (previousRequest != null) {
                tell(sender, "confirm-overwrite");
            }
            ConfirmRequest request = confirms.get(player.getUniqueId());
            tell(sender, "confirm-prompt", Map.of("command", commandText, "code", request.code,
                    "seconds", Long.toString(Math.max(1, getConfig().getLong("confirm-timeout-seconds", 60)))));
            return;
        }
        continueAction(sender, commandText, authorizationRequired, action);
    }

    private void continueAction(CommandSender sender, String commandText, boolean authorizationRequired, Runnable action) {
        if (!authorizationRequired || !(sender instanceof Player)
                || permissions.tier(sender) == Tier.OWNER || permissions.hasBypass(sender)) {
            action.run();
            return;
        }
        if (!(sender instanceof Player requester)) {
            action.run();
            return;
        }
        if (requesterAuths.containsKey(requester.getUniqueId())) {
            tell(sender, "auth-pending");
            return;
        }
        String code;
        do {
            code = CodeGenerator.authorizationCode();
        } while (auths.containsKey(code));
        long timeout = Math.max(1, getConfig().getLong("authorization-timeout-seconds", 120));
        String reason = commandText.contains(" ") ? commandText.substring(commandText.indexOf(' ') + 1) : commandText;
        AuthRequest request = new AuthRequest(requester.getUniqueId(), requester.getName(), commandText,
                code, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeout), action);
        auths.put(code, request);
        requesterAuths.put(requester.getUniqueId(), code);
        String broadcast = message("auth-prompt", Map.of("requester", requester.getName(), "command", commandText,
                "reason", reason, "code", code));
        Bukkit.getOnlinePlayers().stream().filter(player -> permissions.tier(player).atLeast(Tier.MANAGER))
                .forEach(player -> player.sendMessage(broadcast));
        getLogger().info(ChatColor.stripColor(broadcast));
        tell(sender, "auth-waiting");
    }

    private boolean authorize(CommandSender sender, String[] args) {
        if (!requireTier(sender, Tier.MANAGER)) {
            return true;
        }
        if (args.length != 1) {
            return usage(sender, "/authorize <code>");
        }
        AuthRequest request = auths.get(args[0].toUpperCase(Locale.ROOT));
        if (request == null) {
            tell(sender, "auth-invalid");
            return true;
        }
        if (request.expiresAt < System.currentTimeMillis()) {
            removeAuth(request);
            tell(sender, "auth-invalid");
            Player requester = Bukkit.getPlayer(request.requester);
            if (requester != null) {
                tell(requester, "auth-expired");
            }
            return true;
        }
        if (sender instanceof Player player && player.getUniqueId().equals(request.requester)) {
            tell(sender, "auth-self");
            return true;
        }
        if (!auths.remove(request.code, request)) {
            tell(sender, "auth-invalid");
            return true;
        }
        requesterAuths.remove(request.requester, request.code);
        String name = sender instanceof Player ? sender.getName() : "Console";
        Player requester = Bukkit.getPlayer(request.requester);
        if (requester != null) {
            tell(requester, "auth-success", Map.of("authorizer", name));
        }
        auditName(name, request.requesterName, "auth", request.command);
        auditAuthorization(name, request.requesterName, request.command);
        if (requester == null || !requester.isOnline()) {
            return true;
        }
        request.action.run();
        return true;
    }

    private void removeAuth(AuthRequest request) {
        auths.remove(request.code, request);
        requesterAuths.remove(request.requester, request.code);
    }

    private void expireRequests() {
        long now = System.currentTimeMillis();
        for (AuthRequest request : auths.values()) {
            if (request.expiresAt < now && auths.remove(request.code, request)) {
                requesterAuths.remove(request.requester, request.code);
                Player requester = Bukkit.getPlayer(request.requester);
                if (requester != null) {
                    tell(requester, "auth-expired");
                }
            }
        }
        for (Map.Entry<UUID, ConfirmRequest> entry : confirms.entrySet()) {
            ConfirmRequest request = entry.getValue();
            if (request.expiresAt < now && confirms.remove(entry.getKey(), request)) {
                Player player = Bukkit.getPlayer(entry.getKey());
                if (player != null) {
                    tell(player, "confirm-expired");
                }
            }
        }
        mutes.entrySet().removeIf(entry -> entry.getValue() < now);
    }

    private boolean checkTarget(CommandSender sender, OfflinePlayer target) {
        if (sender instanceof Player && permissions.tier(sender) != Tier.OWNER && permissions.isOwner(target.getUniqueId())) {
            tell(sender, "target-immune");
            return false;
        }
        if (sender instanceof Player && permissions.tier(sender) != Tier.OWNER && permissions.isAvailable()
                && Bukkit.getPlayer(target.getUniqueId()) == null
                && getLuckPerms().getUserManager().getUser(target.getUniqueId()) == null) {
            sender.sendMessage(ChatColor.RED + "Cannot verify this offline target's LuckPerms groups; action refused.");
            return false;
        }
        return true;
    }

    private LuckPerms getLuckPerms() {
        if (!permissions.isAvailable()) {
            return null;
        }
        try {
            return LuckPermsProvider.get();
        } catch (IllegalStateException exception) {
            return null;
        }
    }

    private boolean usage(CommandSender sender, String usage) {
        tell(sender, "usage", Map.of("usage", usage));
        return true;
    }

    private OfflinePlayer findOffline(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online;
        }
        for (OfflinePlayer offline : Bukkit.getOfflinePlayers()) {
            if (name.equalsIgnoreCase(offline.getName())) {
                return offline;
            }
        }
        OfflinePlayer possible = Bukkit.getOfflinePlayerIfCached(name);
        return possible != null && possible.hasPlayedBefore() ? possible : null;
    }

    private String safeName(OfflinePlayer player) {
        return player.getName() == null ? player.getUniqueId().toString() : player.getName();
    }

    private void audit(CommandSender sender, String target, String action, String reason) {
        auditName(sender.getName(), target, action, reason);
    }

    private void auditName(String actor, String target, String action, String reason) {
        File file = new File(dataDirectory, "audit.log");
        String safeReason = reason.replace('\n', ' ').replace('\r', ' ');
        try {
            java.nio.file.Files.writeString(file.toPath(),
                    "[" + AUDIT_TIME.format(Instant.now()) + "] " + actor + " -> " + target + " : "
                            + action + " : " + safeReason + System.lineSeparator(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException exception) {
            getLogger().severe("Could not append audit.log: " + exception.getMessage());
        }
    }

    private void auditAuthorization(String authorizer, String requester, String command) {
        File file = new File(dataDirectory, "audit.log");
        try {
            java.nio.file.Files.writeString(file.toPath(),
                    "[AUTH] " + authorizer + " authorized " + requester + " to " + command
                            + System.lineSeparator(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException exception) {
            getLogger().severe("Could not append audit.log: " + exception.getMessage());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        confirms.remove(uuid);
        lastConfirmAt.remove(uuid);
        vanished.remove(uuid);
        frozen.remove(uuid);
        String pendingCode = requesterAuths.get(uuid);
        if (pendingCode != null) {
            AuthRequest pending = auths.get(pendingCode);
            if (pending != null) {
                removeAuth(pending);
            }
        }
    }

    @EventHandler
    public void onChat(AsyncPlayerChatEvent event) {
        Long expires = mutes.get(event.getPlayer().getUniqueId());
        if (expires != null && expires > System.currentTimeMillis()) {
            event.setCancelled(true);
            tell(event.getPlayer(), "muted");
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        if (!frozen.contains(event.getPlayer().getUniqueId()) || event.getTo() == null) {
            return;
        }
        if (event.getFrom().getX() != event.getTo().getX() || event.getFrom().getZ() != event.getTo().getZ()) {
            event.setTo(event.getFrom());
        }
    }

    @EventHandler
    public void onLogin(PlayerLoginEvent event) {
        String key = event.getPlayer().getUniqueId().toString();
        if (!bans.contains(key)) {
            return;
        }
        long expires = bans.getLong(key + ".expires", -1);
        if (expires != -1 && expires <= System.currentTimeMillis()) {
            bans.set(key, null);
            saveYaml(bans, "bans.yml");
            return;
        }
        event.disallow(PlayerLoginEvent.Result.KICK_BANNED,
                ChatColor.RED + "Banned: " + bans.getString(key + ".reason", "Banned by staff"));
    }

    @EventHandler
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        String raw = event.getMessage().substring(1);
        String root = raw.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        String commandName = root.contains(":") ? root.substring(root.lastIndexOf(':') + 1) : root;
        if (getConfig().getStringList("blocked-commands").stream()
                .anyMatch(blocked -> blocked.equalsIgnoreCase(commandName))
                && !permissions.hasBlockedBypass(event.getPlayer()) && !permissions.hasBypass(event.getPlayer())) {
            event.setCancelled(true);
            tell(event.getPlayer(), "unknown-command");
            audit(event.getPlayer(), "server", "blocked-command", "/" + commandName);
            return;
        }
        if ((Set.of("gamemode", "gm", "give").contains(commandName)
                || commandName.equals("tp") && root.contains(":"))) {
            event.setCancelled(true);
            Player player = event.getPlayer();
            if (!requireTier(player, Tier.ADMIN)) {
                return;
            }
            String commandText = event.getMessage();
            requestAction(player, commandText, false, () -> {
                Bukkit.dispatchCommand(player, commandText.substring(1));
                audit(player, "server", commandName, commandText.substring(1));
            });
        }
    }

    private record ConfirmRequest(String code, String command, long expiresAt,
                                  boolean authorizationRequired, Runnable action) {
    }

    private record AuthRequest(UUID requester, String requesterName, String command, String code,
                               long expiresAt, Runnable action) {
    }
}
