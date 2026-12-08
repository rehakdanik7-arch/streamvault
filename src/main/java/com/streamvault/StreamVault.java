package com.streamvault;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.NamespacedKey;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

public class StreamVault extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer LS = LegacyComponentSerializer.legacyAmpersand();

    // ---------- state ----------
    private final List<Material> allItems = new ArrayList<>();
    private final Map<UUID, Draft> drafts = new HashMap<>();
    private final Map<String, Double> droppers = new HashMap<>(); // "world;x;y;z" -> payout per drop
    private Auction auction;

    private double auctionIncome, gambleIn, gambleOut;

    static class Draft {
        Material mat;
        int amount = 1, seconds = 60;
        double start = 100;
        Draft(Material m) { mat = m; }
    }

    static class Auction {
        Material mat;
        int amount, remaining, total;
        double bid;
        UUID bidder;
        String bidderName;
        String startedBy;
        BukkitTask task;
        BossBar bar;
    }

    static class VaultHolder implements InventoryHolder {
        final String type;
        final int page;
        Inventory inv;
        VaultHolder(String type, int page) { this.type = type; this.page = page; }
        @Override public Inventory getInventory() { return inv; }
    }

    // ---------- lifecycle ----------
    @Override
    public void onEnable() {
        for (Material m : Material.values()) {
            if (m.isItem() && !m.isAir() && !m.name().startsWith("LEGACY_")) allItems.add(m);
        }
        allItems.sort(Comparator.comparing(Enum::name));
        loadData();
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("StreamVault enabled with " + allItems.size() + " selectable items.");
    }

    @Override
    public void onDisable() {
        if (auction != null) endAuction(true);
        saveData();
    }

    private void loadData() {
        reloadConfig();
        auctionIncome = getConfig().getDouble("stats.auction-income");
        gambleIn = getConfig().getDouble("stats.gamble-in");
        gambleOut = getConfig().getDouble("stats.gamble-out");
        droppers.clear();
        var sec = getConfig().getConfigurationSection("droppers");
        if (sec != null) for (String k : sec.getKeys(false)) droppers.put(k.replace('|', ';'), sec.getDouble(k));
    }

    private void saveData() {
        getConfig().set("stats.auction-income", auctionIncome);
        getConfig().set("stats.gamble-in", gambleIn);
        getConfig().set("stats.gamble-out", gambleOut);
        getConfig().set("droppers", null);
        droppers.forEach((k, v) -> getConfig().set("droppers." + k.replace(';', '|'), v));
        saveConfig();
    }

    // ---------- helpers ----------
    private static Component txt(String s) {
        return LS.deserialize(s).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack icon(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(txt(name));
        if (lore.length > 0) meta.lore(Arrays.stream(lore).map(StreamVault::txt).toList());
        it.setItemMeta(meta);
        return it;
    }

    private static String fmtTime(int s) {
        return (s / 60) + "m " + (s % 60) + "s";
    }

    private static String money(double d) {
        return (d == Math.floor(d)) ? String.valueOf((long) d) : String.format("%.2f", d);
    }

    private static String pretty(Material m) {
        String[] parts = m.name().toLowerCase().split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1)).append(' ');
        return sb.toString().trim();
    }

    private Inventory create(String type, int page, int size, String title) {
        VaultHolder h = new VaultHolder(type, page);
        Inventory inv = Bukkit.createInventory(h, size, LS.deserialize(title));
        h.inv = inv;
        return inv;
    }

    private void fill(Inventory inv) {
        ItemStack pane = icon(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < inv.getSize(); i++) inv.setItem(i, pane);
    }

    // ---------- GUIs ----------
    private void openMain(Player p) {
        Inventory inv = create("main", 0, 27, "&6&lStreamVault");
        fill(inv);
        inv.setItem(11, icon(Material.GOLD_BLOCK, "&e&lCreate Auction", "&7Pick an item, set the timer", "&7and start the bidding."));
        inv.setItem(13, icon(Material.WRITABLE_BOOK, "&b&lProfit / Loss", "&7See what you made and lost."));
        inv.setItem(15, icon(Material.BARRIER, "&c&lCancel Auction", auction == null ? "&7No auction running." : "&7Click to cancel the live auction."));
        p.openInventory(inv);
    }

    private void openPicker(Player p, int page) {
        int maxPage = (allItems.size() - 1) / 45;
        page = Math.max(0, Math.min(page, maxPage));
        Inventory inv = create("picker", page, 54, "&6Pick an item &7(" + (page + 1) + "/" + (maxPage + 1) + ")");
        for (int i = 0; i < 45; i++) {
            int idx = page * 45 + i;
            if (idx >= allItems.size()) break;
            Material m = allItems.get(idx);
            inv.setItem(i, icon(m, "&f" + pretty(m), "&aClick to select"));
        }
        ItemStack pane = icon(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 45; i < 54; i++) inv.setItem(i, pane);
        inv.setItem(45, icon(Material.ARROW, "&ePrevious page"));
        inv.setItem(49, icon(Material.OAK_DOOR, "&cBack"));
        inv.setItem(53, icon(Material.ARROW, "&eNext page"));
        p.openInventory(inv);
    }

    private void openSettings(Player p) {
        Draft d = drafts.get(p.getUniqueId());
        if (d == null) { openPicker(p, 0); return; }
        Inventory inv = create("settings", 0, 27, "&6Auction setup");
        fill(inv);

        ItemStack shown = new ItemStack(d.mat, Math.max(1, Math.min(d.amount, d.mat.getMaxStackSize())));
        ItemMeta meta = shown.getItemMeta();
        meta.displayName(txt("&f&l" + pretty(d.mat) + " &7x" + d.amount));
        shown.setItemMeta(meta);
        inv.setItem(4, shown);
        inv.setItem(3, icon(Material.RED_STAINED_GLASS_PANE, "&c-1 amount"));
        inv.setItem(5, icon(Material.LIME_STAINED_GLASS_PANE, "&a+1 amount"));

        inv.setItem(10, icon(Material.RED_CONCRETE, "&c-1 minute"));
        inv.setItem(11, icon(Material.RED_STAINED_GLASS, "&c-10 seconds"));
        inv.setItem(12, icon(Material.CLOCK, "&e&lTimer: &f" + fmtTime(d.seconds)));
        inv.setItem(13, icon(Material.LIME_STAINED_GLASS, "&a+10 seconds"));
        inv.setItem(14, icon(Material.LIME_CONCRETE, "&a+1 minute"));

        inv.setItem(19, icon(Material.RED_CONCRETE, "&c-100 start price"));
        inv.setItem(20, icon(Material.RED_STAINED_GLASS, "&c-10 start price"));
        inv.setItem(21, icon(Material.GOLD_INGOT, "&e&lStart price: &f" + money(d.start)));
        inv.setItem(22, icon(Material.LIME_STAINED_GLASS, "&a+10 start price"));
        inv.setItem(23, icon(Material.LIME_CONCRETE, "&a+100 start price"));

        inv.setItem(18, icon(Material.OAK_DOOR, "&cBack to items"));
        inv.setItem(26, icon(Material.EMERALD_BLOCK, "&a&lSTART AUCTION"));
        p.openInventory(inv);
    }

    private void openStats(Player p) {
        Inventory inv = create("stats", 0, 27, "&bProfit / Loss");
        fill(inv);
        double made = auctionIncome + gambleIn;
        double net = made - gambleOut;
        inv.setItem(10, icon(Material.EMERALD, "&a&lAuction income", "&f" + money(auctionIncome)));
        inv.setItem(12, icon(Material.GOLD_INGOT, "&a&lGambling intake", "&7Money players lost to you", "&f" + money(gambleIn)));
        inv.setItem(14, icon(Material.REDSTONE, "&c&lGambling payouts", "&7Money you paid out", "&f" + money(gambleOut)));
        inv.setItem(16, icon(Material.PAPER, "&e&lTotal made", "&f" + money(made)));
        inv.setItem(22, net >= 0
                ? icon(Material.LIME_DYE, "&a&lNET PROFIT: +" + money(net))
                : icon(Material.RED_DYE, "&c&lNET LOSS: " + money(net)));
        inv.setItem(18, icon(Material.OAK_DOOR, "&cBack"));
        inv.setItem(26, icon(Material.TNT, "&4&lRESET RUN", "&7Shift-click to wipe all stats."));
        p.openInventory(inv);
    }

    // ---------- click handling ----------
    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof VaultHolder) e.setCancelled(true);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof VaultHolder h)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() == null || e.getClickedInventory() != e.getView().getTopInventory()) return;
        if (!p.hasPermission("streamvault.admin")) { p.closeInventory(); return; }
        int slot = e.getSlot();

        switch (h.type) {
            case "main" -> {
                if (slot == 11) openPicker(p, 0);
                else if (slot == 13) openStats(p);
                else if (slot == 15) {
                    if (auction != null) { endAuction(true); p.sendMessage(txt("&cAuction cancelled.")); }
                    p.closeInventory();
                }
            }
            case "picker" -> {
                if (slot < 45) {
                    int idx = h.page * 45 + slot;
                    if (idx < allItems.size()) {
                        drafts.put(p.getUniqueId(), new Draft(allItems.get(idx)));
                        openSettings(p);
                    }
                } else if (slot == 45) openPicker(p, h.page - 1);
                else if (slot == 53) openPicker(p, h.page + 1);
                else if (slot == 49) openMain(p);
            }
            case "settings" -> {
                Draft d = drafts.get(p.getUniqueId());
                if (d == null) { openPicker(p, 0); return; }
                switch (slot) {
                    case 3 -> d.amount = Math.max(1, d.amount - 1);
                    case 5 -> d.amount = Math.min(d.mat.getMaxStackSize(), d.amount + 1);
                    case 10 -> d.seconds = Math.max(10, d.seconds - 60);
                    case 11 -> d.seconds = Math.max(10, d.seconds - 10);
                    case 13 -> d.seconds += 10;
                    case 14 -> d.seconds += 60;
                    case 19 -> d.start = Math.max(0, d.start - 100);
                    case 20 -> d.start = Math.max(0, d.start - 10);
                    case 22 -> d.start += 10;
                    case 23 -> d.start += 100;
                    case 18 -> { openPicker(p, 0); return; }
                    case 26 -> { startAuction(p, d); p.closeInventory(); return; }
                    default -> { return; }
                }
                openSettings(p);
            }
            case "stats" -> {
                if (slot == 18) openMain(p);
                else if (slot == 26 && e.isShiftClick()) {
                    auctionIncome = gambleIn = gambleOut = 0;
                    saveData();
                    openStats(p);
                }
            }
            default -> { }
        }
    }

    // ---------- auction logic ----------
    private void startAuction(Player starter, Draft d) {
        if (auction != null) { starter.sendMessage(txt("&cAn auction is already running.")); return; }
        Auction a = new Auction();
        a.mat = d.mat;
        a.amount = d.amount;
        a.total = a.remaining = d.seconds;
        a.bid = d.start;
        a.startedBy = starter.getName();
        a.bar = BossBar.bossBar(LS.deserialize(""), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        auction = a;

        Bukkit.broadcast(LS.deserialize("&6&l[AUCTION] &e" + a.amount + "x " + pretty(a.mat)
                + " &7- starting at &f" + money(a.bid) + " &7- bid with &f/bid <amount>"));
        for (Player pl : Bukkit.getOnlinePlayers()) pl.showBossBar(a.bar);

        a.task = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (auction == null) return;
            auction.remaining--;
            if (auction.remaining <= 0) { endAuction(false); return; }
            updateBar();
            int r = auction.remaining;
            if (r == 30 || r == 10 || r <= 5) {
                Bukkit.broadcast(LS.deserialize("&6[AUCTION] &e" + r + "s left! &7Top bid: &f"
                        + money(auction.bid) + (auction.bidderName != null ? " by " + auction.bidderName : " (no bids)")));
            }
        }, 20L, 20L);
        updateBar();
    }

    private void updateBar() {
        Auction a = auction;
        a.bar.name(LS.deserialize("&6" + a.amount + "x " + pretty(a.mat) + " &8| &e" + fmtTime(a.remaining)
                + " &8| &fBid: " + money(a.bid) + (a.bidderName != null ? " (" + a.bidderName + ")" : "")));
        a.bar.progress(Math.max(0f, Math.min(1f, (float) a.remaining / Math.max(a.total, a.remaining))));
        if (a.remaining <= 10) a.bar.color(BossBar.Color.RED);
    }

    private void endAuction(boolean cancelled) {
        Auction a = auction;
        auction = null;
        if (a == null) return;
        a.task.cancel();
        for (Player pl : Bukkit.getOnlinePlayers()) pl.hideBossBar(a.bar);
        if (cancelled) { Bukkit.broadcast(LS.deserialize("&c[AUCTION] Cancelled.")); return; }

        if (a.bidderName == null) {
            Bukkit.broadcast(LS.deserialize("&6[AUCTION] &7Ended with no bids."));
            return;
        }
        auctionIncome += a.bid;
        saveData();
        Bukkit.broadcast(LS.deserialize("&6&l[AUCTION] SOLD! &e" + a.bidderName + " &7won &e" + a.amount + "x "
                + pretty(a.mat) + " &7for &f" + money(a.bid)));
        Player winner = Bukkit.getPlayer(a.bidder);
        if (winner != null) {
            ItemStack stack = new ItemStack(a.mat, a.amount);
            winner.getInventory().addItem(stack).values()
                    .forEach(left -> winner.getWorld().dropItemNaturally(winner.getLocation(), left));
        }
    }

    private boolean handleBid(Player p, String[] args) {
        if (auction == null) { p.sendMessage(txt("&cNo auction running.")); return true; }
        if (args.length != 1) { p.sendMessage(txt("&cUsage: /bid <amount>")); return true; }
        double amt;
        try { amt = Double.parseDouble(args[0]); } catch (NumberFormatException ex) {
            p.sendMessage(txt("&cThat is not a number.")); return true;
        }
        boolean first = auction.bidderName == null;
        double min = first ? auction.bid : auction.bid + 1;
        if (amt < min) { p.sendMessage(txt("&cYou must bid at least &f" + money(min))); return true; }
        auction.bid = amt;
        auction.bidder = p.getUniqueId();
        auction.bidderName = p.getName();
        if (auction.remaining < 10) { auction.remaining += 10; auction.total = Math.max(auction.total, auction.remaining); } // anti-snipe
        Bukkit.broadcast(LS.deserialize("&6[AUCTION] &e" + p.getName() + " &7bids &f" + money(amt)));
        updateBar();
        return true;
    }

    // ---------- vault wand (right-click to open the menu) ----------
    private NamespacedKey wandKey() { return new NamespacedKey(this, "vault_wand"); }

    private ItemStack makeWand() {
        ItemStack it = icon(Material.NETHER_STAR, "&6&lVault Wand", "&7Right-click to open StreamVault.");
        ItemMeta meta = it.getItemMeta();
        meta.getPersistentDataContainer().set(wandKey(), PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(meta);
        return it;
    }

    private boolean isWand(ItemStack it) {
        return it != null && it.hasItemMeta()
                && it.getItemMeta().getPersistentDataContainer().has(wandKey(), PersistentDataType.BYTE);
    }

    @EventHandler
    public void onWandUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (!isWand(e.getItem())) return;
        e.setCancelled(true);
        if (e.getPlayer().hasPermission("streamvault.admin")) openMain(e.getPlayer());
    }

    // ---------- dropper gambling tracking ----------
    private static String key(Location l) {
        return l.getWorld().getName() + ";" + l.getBlockX() + ";" + l.getBlockY() + ";" + l.getBlockZ();
    }

    @EventHandler
    public void onDispense(BlockDispenseEvent e) {
        if (e.getBlock().getType() != Material.DROPPER) return;
        Double payout = droppers.get(key(e.getBlock().getLocation()));
        if (payout == null) return;
        gambleOut += payout;
        saveData();
    }

    // ---------- commands ----------
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }

        if (cmd.getName().equalsIgnoreCase("bid")) return handleBid(p, args);

        if (args.length == 0) { openMain(p); return true; }
        switch (args[0].toLowerCase()) {
            case "stats" -> openStats(p);
            case "wand" -> {
                p.getInventory().addItem(makeWand());
                p.sendMessage(txt("&aHere is your Vault Wand. Right-click with it to open the menu."));
            }
            case "item" -> {
                if (args.length < 2) { p.sendMessage(txt("&cUsage: /vault item <name>")); return true; }
                Material m = Material.matchMaterial(args[1]);
                if (m == null || !allItems.contains(m)) { p.sendMessage(txt("&cUnknown item.")); return true; }
                drafts.put(p.getUniqueId(), new Draft(m));
                openSettings(p);
            }
            case "in", "out" -> {
                if (args.length < 2) { p.sendMessage(txt("&cUsage: /vault " + args[0] + " <amount>")); return true; }
                try {
                    double v = Double.parseDouble(args[1]);
                    if (args[0].equalsIgnoreCase("in")) gambleIn += v; else gambleOut += v;
                    saveData();
                    p.sendMessage(txt("&aLogged " + money(v) + " as gambling " + args[0].toLowerCase() + "."));
                } catch (NumberFormatException ex) { p.sendMessage(txt("&cThat is not a number.")); }
            }
            case "dropper" -> {
                if (args.length < 2) { p.sendMessage(txt("&cUsage: /vault dropper add <payout> | remove")); return true; }
                Block b = p.getTargetBlockExact(6);
                if (b == null || b.getType() != Material.DROPPER) { p.sendMessage(txt("&cLook at a dropper (within 6 blocks).")); return true; }
                if (args[1].equalsIgnoreCase("remove")) {
                    droppers.remove(key(b.getLocation()));
                    saveData();
                    p.sendMessage(txt("&eDropper unregistered."));
                } else if (args[1].equalsIgnoreCase("add") && args.length >= 3) {
                    try {
                        double v = Double.parseDouble(args[2]);
                        droppers.put(key(b.getLocation()), v);
                        saveData();
                        p.sendMessage(txt("&aDropper registered. Every drop counts as &f" + money(v) + " &apaid out."));
                    } catch (NumberFormatException ex) { p.sendMessage(txt("&cThat is not a number.")); }
                } else p.sendMessage(txt("&cUsage: /vault dropper add <payout> | remove"));
            }
            default -> openMain(p);
        }
        return true;
    }
}
