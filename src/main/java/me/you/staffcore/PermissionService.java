package me.you.staffcore;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.user.User;
import net.luckperms.api.query.QueryOptions;
import net.luckperms.api.util.Tristate;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.UUID;

final class PermissionService {
    private final StaffCorePlugin plugin;
    private LuckPerms luckPerms;

    PermissionService(StaffCorePlugin plugin) {
        this.plugin = plugin;
    }

    void setLuckPerms(LuckPerms luckPerms) {
        this.luckPerms = luckPerms;
    }

    boolean isAvailable() {
        return luckPerms != null;
    }

    Tier tier(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            return Tier.OWNER;
        }
        return tier(player.getUniqueId());
    }

    Tier tier(UUID uuid) {
        if (luckPerms == null) {
            return Tier.MEMBER;
        }
        User user = luckPerms.getUserManager().getUser(uuid);
        if (user == null) {
            return Tier.MEMBER;
        }
        QueryOptions queryOptions = luckPerms.getContextManager().getQueryOptions(user)
                .orElse(QueryOptions.defaultContextualOptions());
        boolean insensitive = plugin.getConfig().getBoolean("case-insensitive-groups", false);
        if (hasExactGroup(user, queryOptions, "owner", insensitive)
                || hasExactGroup(user, queryOptions, "coowner", insensitive)) {
            return Tier.OWNER;
        }
        if (hasExactGroup(user, queryOptions, "manager", insensitive)) {
            return Tier.MANAGER;
        }
        if (hasExactGroup(user, queryOptions, "admin", insensitive)) {
            return Tier.ADMIN;
        }
        return Tier.MEMBER;
    }

    boolean isOwner(UUID uuid) {
        return tier(uuid) == Tier.OWNER;
    }

    boolean hasBypass(CommandSender sender) {
        return sender instanceof Player player && hasNode(player.getUniqueId(), "staffcore.bypass");
    }

    boolean hasBlockedBypass(CommandSender sender) {
        return sender instanceof Player player && hasNode(player.getUniqueId(), "staffcore.bypass.blocked");
    }

    private boolean hasNode(UUID uuid, String node) {
        if (luckPerms == null) {
            return false;
        }
        User user = luckPerms.getUserManager().getUser(uuid);
        return user != null && user.getCachedData().getPermissionData().checkPermission(node) == Tristate.TRUE;
    }

    private boolean hasExactGroup(User user, QueryOptions options, String expected, boolean insensitive) {
        for (var group : user.getInheritedGroups(options)) {
            if (insensitive ? group.getName().toLowerCase(Locale.ROOT).equals(expected.toLowerCase(Locale.ROOT))
                    : group.getName().equals(expected)) {
                return true;
            }
        }
        return false;
    }
}
