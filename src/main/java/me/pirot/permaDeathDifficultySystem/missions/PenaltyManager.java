package me.pirot.permaDeathDifficultySystem.missions;

import me.pirot.permaDeathDifficultySystem.PermaDeathDifficultySystem;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Manages inventory-slot penalties. Locked slots prevent players from placing,
 * taking, dropping, or swapping items in those slots, displaying a red "🔒 LOCKED SLOT" barrier item.
 *
 * Items are NEVER lost or deleted when a slot is locked: any real item present is automatically
 * moved to an open inventory slot (or dropped at feet if inventory is full).
 */
public class PenaltyManager implements Listener {

    /**
     * How often the enforcement sweep runs, in ticks. 10 ticks (0.5s) is a compromise:
     * short enough that any slot-lock bypass is corrected before the player can act on
     * it, long enough that scanning players with penalties is not a per-tick cost.
     */
    private static final long ENFORCEMENT_PERIOD_TICKS = 10L;

    private final PermaDeathDifficultySystem plugin;
    private final NamespacedKey barrierKey;

    // Player UUID -> Set of locked slot indices
    private final Map<UUID, Set<Integer>> playerPenalties = new HashMap<>();

    private File dataFile;
    private FileConfiguration data;

    public PenaltyManager(PermaDeathDifficultySystem plugin) {
        this.plugin = plugin;
        this.barrierKey = new NamespacedKey(plugin, "locked_slot_barrier");
        loadData();
    }

    /**
     * Starts the continuous enforcement sweep.
     *
     * <p>Event-driven re-stamping ({@link #scheduleRefresh}) only runs when the player
     * clicks, drags, or picks something up — if a lock bypass does not go through any of
     * those paths, the barrier can stay missing until the player rejoins. The sweep
     * guarantees that any missing barrier returns within {@link #ENFORCEMENT_PERIOD_TICKS}
     * regardless of what caused it to leave.
     */
    public void startEnforcement() {
        Bukkit.getScheduler().runTaskTimer(plugin,
                this::enforceAllLocks, ENFORCEMENT_PERIOD_TICKS, ENFORCEMENT_PERIOD_TICKS);
    }

    private void enforceAllLocks() {
        if (playerPenalties.isEmpty()) return;
        for (UUID uuid : playerPenalties.keySet()) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null && player.isOnline()) {
                enforceLocks(player);
            }
        }
    }

    /**
     * Cheap variant of {@link #refreshInventory} for the ticker: only touches locked
     * slots. Does not scan for stray barriers in non-locked slots, since the only way one
     * ends up there is a bypass path we already protect against. Skipping that scan keeps
     * the per-tick cost O(locked slots) instead of O(inventory size).
     */
    private void enforceLocks(Player player) {
        Set<Integer> lockedSlots = getLockedSlots(player.getUniqueId());
        boolean changed = false;
        for (int slot : lockedSlots) {
            ItemStack current = player.getInventory().getItem(slot);
            if (!isBarrierItem(current)) {
                ensureSlotLocked(player, slot);
                changed = true;
            }
        }
        if (changed) {
            player.updateInventory();
        }
    }

    private void loadData() {
        dataFile = new File(plugin.getDataFolder(), "penalty_data.yml");
        if (!dataFile.exists()) {
            try {
                dataFile.createNewFile();
            } catch (IOException e) {
                plugin.getLogger().severe("Could not create penalty_data.yml: " + e.getMessage());
            }
        }
        data = YamlConfiguration.loadConfiguration(dataFile);

        if (data.contains("penalties")) {
            for (String uuidStr : data.getConfigurationSection("penalties").getKeys(false)) {
                UUID uuid = UUID.fromString(uuidStr);
                Set<Integer> slots = new HashSet<>(data.getIntegerList("penalties." + uuidStr));
                playerPenalties.put(uuid, slots);
            }
        }
    }

    public void saveData() {
        // Clear first: only ever adding keys means removed penalties come back on restart.
        data.set("penalties", null);
        for (Map.Entry<UUID, Set<Integer>> entry : playerPenalties.entrySet()) {
            data.set("penalties." + entry.getKey().toString(), new ArrayList<>(entry.getValue()));
        }
        try {
            data.save(dataFile);
        } catch (IOException e) {
            plugin.getLogger().severe("Could not save penalty_data.yml: " + e.getMessage());
        }
    }

    /**
     * Creates the visual indicator item for locked slots.
     */
    public ItemStack createBarrierItem() {
        ItemStack item = new ItemStack(Material.RED_STAINED_GLASS_PANE);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text("🔒 LOCKED SLOT 🔒", NamedTextColor.RED, TextDecoration.BOLD));
            List<Component> lore = new ArrayList<>();
            lore.add(Component.text("This slot is locked as a penalty", NamedTextColor.GRAY));
            lore.add(Component.text("for a missed daily mission.", NamedTextColor.GRAY));
            meta.lore(lore);
            meta.getPersistentDataContainer().set(barrierKey, PersistentDataType.BYTE, (byte) 1);
            item.setItemMeta(meta);
        }
        return item;
    }

    /**
     * Checks if an item is a locked slot barrier indicator.
     */
    public boolean isBarrierItem(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        return meta.getPersistentDataContainer().has(barrierKey, PersistentDataType.BYTE);
    }

    /**
     * Ensures a specific locked slot has a barrier item, relocating any real item in that slot
     * to a free inventory slot so items are NEVER lost or deleted.
     */
    private void ensureSlotLocked(Player player, int slot) {
        ItemStack current = player.getInventory().getItem(slot);
        if (current != null && current.getType() != Material.AIR && !isBarrierItem(current)) {
            // Real item found in a locked slot! Clear locked slot first
            player.getInventory().setItem(slot, null);

            // Find an open, non-locked slot in player inventory (0-35)
            int freeSlot = -1;
            Set<Integer> lockedSlots = getLockedSlots(player.getUniqueId());
            for (int i = 0; i < 36; i++) {
                if (!lockedSlots.contains(i)) {
                    ItemStack invItem = player.getInventory().getItem(i);
                    if (invItem == null || invItem.getType() == Material.AIR) {
                        freeSlot = i;
                        break;
                    }
                }
            }

            if (freeSlot != -1) {
                player.getInventory().setItem(freeSlot, current);
                player.sendMessage(Component.text("§eItem relocated to an open inventory slot because slot " + slot + " is locked."));
            } else {
                // Inventory full, drop at feet safely
                player.getWorld().dropItemNaturally(player.getLocation(), current);
                player.sendMessage(Component.text("§cInventory full! Item dropped at your feet because slot " + slot + " is locked."));
            }
        }
        // Set barrier item in locked slot
        player.getInventory().setItem(slot, createBarrierItem());
    }

    /**
     * Refreshes a player's inventory to ensure all locked slots contain barrier items,
     * and non-locked slots do not contain barrier items.
     *
     * <p>The {@code updateInventory()} resync is skipped when nothing actually changed.
     * The earlier version called it unconditionally, which in creative mode can race with
     * the client's own cursor state right after a pickup click and make the picked-up
     * item appear to vanish — the server sends a full-container packet whose carried-item
     * field doesn't match what the client just drew. Doing nothing when nothing changed
     * means we only resync when we've actually touched a slot.
     */
    public void refreshInventory(Player player) {
        Set<Integer> lockedSlots = getLockedSlots(player.getUniqueId());
        boolean changed = false;

        // Ensure all locked slots have barriers and real items are relocated safely
        for (int slot : lockedSlots) {
            ItemStack current = player.getInventory().getItem(slot);
            if (!isBarrierItem(current)) {
                ensureSlotLocked(player, slot);
                changed = true;
            }
        }

        // Clean up any stray barrier items in non-locked slots
        for (int slot = 0; slot < player.getInventory().getSize(); slot++) {
            if (!lockedSlots.contains(slot)) {
                ItemStack item = player.getInventory().getItem(slot);
                if (isBarrierItem(item)) {
                    player.getInventory().setItem(slot, null);
                    changed = true;
                }
            }
        }

        if (changed) {
            player.updateInventory();
        }
    }

    /**
     * Adds a penalty (locks a slot) for a player.
     */
    public void addPenalty(UUID playerUUID, int slot) {
        applyPenalty(playerUUID, slot);
        saveData();
        plugin.getLogger().info("Added penalty slot " + slot + " for player " + playerUUID);
    }

    /**
     * Locks the same slot for many players with a single save.
     *
     * <p>Used at day rollover, where penalising each player through {@link #addPenalty} would
     * mean one synchronous YAML write per player on the main thread.
     */
    public void addPenalties(Collection<UUID> playerUUIDs, int slot) {
        if (playerUUIDs.isEmpty()) return;

        for (UUID playerUUID : playerUUIDs) {
            applyPenalty(playerUUID, slot);
        }
        saveData();
        plugin.getLogger().info("Added penalty slot " + slot + " for " + playerUUIDs.size() + " player(s)");
    }

    /** Mutates in-memory state and updates the player if online; does not persist. */
    private void applyPenalty(UUID playerUUID, int slot) {
        playerPenalties.computeIfAbsent(playerUUID, k -> new HashSet<>()).add(slot);

        Player player = Bukkit.getPlayer(playerUUID);
        if (player != null) {
            refreshInventory(player);
            player.playSound(player.getLocation(), Sound.BLOCK_CHEST_LOCKED, 1.0f, 0.8f);
        }
    }

    /**
     * Removes a penalty (unlocks a slot) for a player.
     */
    public void removePenalty(UUID playerUUID, int slot) {
        Set<Integer> penalties = playerPenalties.get(playerUUID);
        if (penalties != null) {
            penalties.remove(slot);
            if (penalties.isEmpty()) {
                playerPenalties.remove(playerUUID);
            }
            saveData();
        }

        Player player = Bukkit.getPlayer(playerUUID);
        if (player != null) {
            ItemStack item = player.getInventory().getItem(slot);
            if (isBarrierItem(item)) {
                player.getInventory().setItem(slot, null);
            }
            player.playSound(player.getLocation(), Sound.BLOCK_CHEST_OPEN, 1.0f, 1.2f);
            player.updateInventory();
        }

        plugin.getLogger().info("Removed penalty slot " + slot + " for player " + playerUUID);
    }

    /**
     * Removes all penalties for a player.
     */
    public void removeAllPenalties(UUID playerUUID) {
        Set<Integer> locked = new HashSet<>(getLockedSlots(playerUUID));
        playerPenalties.remove(playerUUID);
        saveData();

        Player player = Bukkit.getPlayer(playerUUID);
        if (player != null) {
            for (int slot : locked) {
                ItemStack item = player.getInventory().getItem(slot);
                if (isBarrierItem(item)) {
                    player.getInventory().setItem(slot, null);
                }
            }
            player.updateInventory();
        }
    }

    /**
     * Checks if a slot is locked for a player.
     */
    public boolean isSlotLocked(UUID playerUUID, int slot) {
        Set<Integer> penalties = playerPenalties.get(playerUUID);
        return penalties != null && penalties.contains(slot);
    }

    /**
     * Gets all locked slots for a player.
     */
    public Set<Integer> getLockedSlots(UUID playerUUID) {
        return playerPenalties.getOrDefault(playerUUID, Collections.emptySet());
    }

    /**
     * Prevents players from placing, taking, or swapping items into locked slots.
     *
     * <p>Slot resolution uses {@link InventoryClickEvent#getClickedInventory()} /
     * {@link InventoryClickEvent#getSlot()} rather than converting the raw slot via the
     * view. The old approach broke for armor and offhand clicks in the player's own
     * crafting view, where {@code convertSlot} does not always map rawSlots 5-8 and 45
     * back to the PlayerInventory indices (36-40). Those slots are precisely the ones
     * missions 1-5 lock, so the earlier version silently let players bypass the lock.
     *
     * <p>Any inventory operation touching a locked slot or the barrier item itself is
     * cancelled. The {@link #startEnforcement} ticker is the backstop for bypass paths
     * we haven't accounted for; this handler does not refresh on every click, because
     * {@code updateInventory()} on every click can race with the client's cursor state
     * after a legitimate pickup in creative mode and make the picked-up item vanish.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        Set<Integer> lockedSlots = getLockedSlots(player.getUniqueId());
        if (lockedSlots.isEmpty()) return;

        ClickType click = event.getClick();
        InventoryAction action = event.getAction();
        boolean cancel = false;

        // 1. Direct click on a locked slot in the player's own inventory.
        Inventory clicked = event.getClickedInventory();
        if (clicked != null && clicked.equals(player.getInventory())
                && lockedSlots.contains(event.getSlot())) {
            cancel = true;
        }

        // 2. Any click that currently touches a barrier item -- in the slot or on the cursor.
        if (isBarrierItem(event.getCurrentItem()) || isBarrierItem(event.getCursor())) {
            cancel = true;
        }

        // 3. Number key swap (1-9): would route an item to the targeted hotbar slot.
        if (click == ClickType.NUMBER_KEY) {
            int hotbarButton = event.getHotbarButton();
            if (hotbarButton >= 0 && lockedSlots.contains(hotbarButton)) {
                cancel = true;
            }
        }

        // 4. Offhand swap (F key within an inventory): would route to or from slot 40.
        if (click == ClickType.SWAP_OFFHAND) {
            int mainhandSlot = player.getInventory().getHeldItemSlot();
            if (lockedSlots.contains(40) || lockedSlots.contains(mainhandSlot)) {
                cancel = true;
            }
        }

        // 5. Shift-click INTO the player inventory: the destination is picked by Minecraft's
        //    fill algorithm, which should skip barrier-occupied slots -- but when the move
        //    direction says "into our inventory," we schedule a refresh in case it didn't.
        //    (The refresh at the end runs unconditionally anyway; this just documents intent.)

        // 6. Double-click item collection vacuums the inventory for matching stacks. If the
        //    cursor is a barrier, that would spread it. (Can't happen while rules 1-2 hold,
        //    but safe to guard.)
        if (click == ClickType.DOUBLE_CLICK && isBarrierItem(event.getCursor())) {
            cancel = true;
        }

        // 7. Drop key (Q / Ctrl+Q) on a barrier.
        if ((click == ClickType.DROP || click == ClickType.CONTROL_DROP)
                && isBarrierItem(event.getCurrentItem())) {
            cancel = true;
        }

        // 8. Any action that explicitly reads as moving items INTO or OUT of a slot we
        //    control -- caught here as a backstop for actions that aren't a plain click
        //    (e.g. HOTBAR_MOVE_AND_READD, COLLECT_TO_CURSOR).
        if (action == InventoryAction.COLLECT_TO_CURSOR
                && isBarrierItem(event.getCursor())) {
            cancel = true;
        }

        if (cancel) {
            // Snapshot the pre-event cursor BEFORE cancelling. In creative mode,
            // event.setCancelled(true) does not reliably preserve the cursor through the
            // creative-slot sync path, and an item being placed into a locked slot would
            // vanish from the cursor instead of staying on it. Restoring it explicitly
            // below is a no-op in survival (the cursor is already right) and a true
            // restore in creative.
            ItemStack preCursor = event.getCursor() == null ? null : event.getCursor().clone();

            event.setCancelled(true);
            player.playSound(player.getLocation(), Sound.BLOCK_CHEST_LOCKED, 1.0f, 1.0f);
            player.sendActionBar(Component.text("🔒 This slot is locked as a mission penalty!",
                    NamedTextColor.RED, TextDecoration.BOLD));
            player.updateInventory();

            if (preCursor != null && preCursor.getType() != Material.AIR
                    && !isBarrierItem(preCursor)) {
                player.setItemOnCursor(preCursor);
            }
        }
        // No next-tick refresh here: the {@link #startEnforcement} ticker running every
        // 500ms is a stronger version of the same guarantee, and the per-click variant was
        // racing with the client's cursor state after a legitimate pickup in creative mode.
    }

    /**
     * Prevents dragging items into locked slots.
     *
     * <p>Uses {@link InventoryDragEvent#getInventorySlots()}, which already returns slot
     * indices resolved to the player's own inventory for drag destinations in that pane --
     * no manual rawSlot/convertSlot translation needed.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        Set<Integer> lockedSlots = getLockedSlots(player.getUniqueId());
        if (lockedSlots.isEmpty()) return;

        boolean touchesLocked = false;
        for (int playerSlot : event.getInventorySlots()) {
            if (lockedSlots.contains(playerSlot)) {
                touchesLocked = true;
                break;
            }
        }
        if (!touchesLocked && isBarrierItem(event.getOldCursor())) {
            touchesLocked = true;
        }

        if (touchesLocked) {
            // Drag has the same creative-mode cursor-loss problem as click: cancel on a
            // drag that touches a locked slot can drop the whole cursor stack. The drag
            // event carries getOldCursor() as the authoritative pre-drag cursor, so we
            // use that directly rather than reading from the view.
            ItemStack preCursor = event.getOldCursor() == null ? null
                    : event.getOldCursor().clone();

            event.setCancelled(true);
            player.playSound(player.getLocation(), Sound.BLOCK_CHEST_LOCKED, 1.0f, 1.0f);
            player.sendActionBar(Component.text("🔒 One or more selected slots are locked!",
                    NamedTextColor.RED, TextDecoration.BOLD));
            player.updateInventory();

            if (preCursor != null && preCursor.getType() != Material.AIR
                    && !isBarrierItem(preCursor)) {
                player.setItemOnCursor(preCursor);
            }
        }
        // Enforcement ticker handles the safety-net refresh.
    }

    /**
     * Prevents offhand item swapping (F key) if mainhand or offhand is locked.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onSwapHandItems(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        int mainhandSlot = player.getInventory().getHeldItemSlot();

        if (isSlotLocked(player.getUniqueId(), 40) || isSlotLocked(player.getUniqueId(), mainhandSlot)) {
            event.setCancelled(true);
            player.playSound(player.getLocation(), Sound.BLOCK_CHEST_LOCKED, 1.0f, 1.0f);
            player.sendActionBar(Component.text("🔒 Off-hand or main hand slot is locked!", NamedTextColor.RED, TextDecoration.BOLD));
            player.updateInventory();
        }
    }

    /**
     * Prevents dropping barrier items or dropping items from locked hotbar slots.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onPlayerDropItem(PlayerDropItemEvent event) {
        Player player = event.getPlayer();
        ItemStack dropped = event.getItemDrop().getItemStack();
        int heldSlot = player.getInventory().getHeldItemSlot();

        if (isBarrierItem(dropped) || isSlotLocked(player.getUniqueId(), heldSlot)) {
            event.setCancelled(true);
            player.playSound(player.getLocation(), Sound.BLOCK_CHEST_LOCKED, 1.0f, 1.0f);
            player.sendActionBar(Component.text("🔒 Cannot drop items from a locked slot!", NamedTextColor.RED, TextDecoration.BOLD));
            player.updateInventory();
        }
    }

    /**
     * Removes barrier items from player drops on death so barrier glass panes don't drop as world items.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerDeath(PlayerDeathEvent event) {
        event.getDrops().removeIf(this::isBarrierItem);
    }

    /**
     * Prevents the barrier item from being placed as a block.
     *
     * <p>Barrier items are red stained glass panes, which are placeable. Without this, a
     * player could scroll to a locked hotbar slot, right-click a block to place the pane
     * in the world, and leave the locked slot empty.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!isBarrierItem(event.getItemInHand())) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        player.updateInventory();
        player.sendActionBar(Component.text("🔒 Locked slots cannot be placed as blocks!",
                NamedTextColor.RED, TextDecoration.BOLD));
    }

    /**
     * Blocks any right-click use of the barrier item.
     *
     * <p>{@link #onBlockPlace} only covers block placement -- there are other item-in-hand
     * interactions a vanilla client can trigger with a glass pane (right-clicking a dirt
     * path to reset it, interacting with a note block, etc.). Any of these consumes the
     * use-tick on the item and some edge cases on 1.19.2 remove the item from the slot.
     * This handler stops them all at the source without having to enumerate each one.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInteract(PlayerInteractEvent event) {
        if (!isBarrierItem(event.getItem())) return;
        event.setCancelled(true);
        event.getPlayer().updateInventory();
    }

    /**
     * Blocks placing the barrier into an item frame, armor stand, or similar.
     *
     * <p>Item-frame placement does not fire {@link InventoryClickEvent} or
     * {@link BlockPlaceEvent} -- it's a straight entity interact that moves the item from
     * the player's hand into the frame. Without this, a player could scroll to a locked
     * hotbar slot, right-click an item frame, and the barrier would leave the inventory.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        ItemStack held = event.getHand() == EquipmentSlot.OFF_HAND
                ? player.getInventory().getItemInOffHand()
                : player.getInventory().getItemInMainHand();
        if (!isBarrierItem(held)) return;
        event.setCancelled(true);
        player.updateInventory();
    }

    /**
     * Re-stamps barriers in locked slots after a world pickup.
     *
     * <p>Minecraft's pickup fill algorithm should skip the barrier-occupied slot, but if
     * any path ever leaves a locked slot empty, this restores the barrier before the next
     * pickup can land there. {@link #ensureSlotLocked} relocates any real item it finds.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        scheduleRefresh(player);
    }

    /**
     * Defers a {@link #refreshInventory} to the next tick, only if the player has active
     * penalties. Used as the backstop so no single bypass path can leave a locked slot
     * usable: whatever happens on this tick, the next tick restores the barrier.
     */
    private void scheduleRefresh(Player player) {
        if (getLockedSlots(player.getUniqueId()).isEmpty()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) refreshInventory(player);
        });
    }

    /**
     * Refreshes locked slots on join.
     */
    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> refreshInventory(player), 20L);
    }

    /**
     * Refreshes locked slots on respawn.
     */
    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> refreshInventory(player), 20L);
    }
}
