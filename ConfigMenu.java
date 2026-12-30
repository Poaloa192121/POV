package me.legendary;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** The /config screens: pick a weapon, then click a number to change it. */
public class ConfigMenu implements Listener {
    private final LegendaryPlugin plugin;
    private final Stats stats;

    private static final class Holder implements InventoryHolder {
        final Weapon weapon; // null on the first screen
        Inventory inventory;
        Holder(Weapon weapon) { this.weapon = weapon; }
        @Override public Inventory getInventory() { return inventory; }
    }

    ConfigMenu(LegendaryPlugin plugin, Stats stats) {
        this.plugin = plugin;
        this.stats = stats;
    }

    private static final int[] WEAPON_SLOTS = {10, 11, 12, 13, 14, 15, 16, 21, 23};
    private static final int BACK = 18, RESET = 26;

    void open(Player p, Weapon weapon) {
        Holder holder = new Holder(weapon);
        holder.inventory = Bukkit.createInventory(holder, 27, weapon == null
                ? Component.text("Configure legendaries", NamedTextColor.DARK_PURPLE)
                : Component.text(weapon.title + " settings", NamedTextColor.DARK_PURPLE));
        fill(holder);
        p.openInventory(holder.inventory);
    }

    /** Slot of each setting: Shift+F on the left, F on the right. */
    private static int slot(Stats.Stat s) {
        return switch (s.key()) {
            case "heal-shift", "damage-shift" -> 11;
            case "cooldown-shift" -> 12;
            case "damage-f" -> 14;
            default -> 15;
        };
    }

    private void fill(Holder holder) {
        Inventory inv = holder.inventory;
        ItemStack pane = button(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < inv.getSize(); i++) inv.setItem(i, pane);
        if (holder.weapon == null) {
            Weapon[] all = Weapon.values();
            for (int i = 0; i < all.length; i++) inv.setItem(WEAPON_SLOTS[i], all[i].item(plugin));
            inv.setItem(4, button(Material.NETHER_STAR, "Pick a weapon to edit",
                    "Numbers save as soon as you click"));
            return;
        }
        inv.setItem(4, holder.weapon.item(plugin));
        for (Stats.Stat s : Stats.of(holder.weapon)) {
            boolean shift = s.key().endsWith("shift");
            Material icon = s.isCooldown() ? Material.CLOCK
                    : s.key().startsWith("heal") ? Material.GLISTERING_MELON_SLICE
                    : shift ? Material.BLAZE_POWDER : Material.FIRE_CHARGE;
            String unit = s.isCooldown() ? " seconds" : " hearts";
            String step = s.isCooldown() ? "5" : "0.5";
            inv.setItem(slot(s), button(icon, s.label() + ": " + stats.get(holder.weapon, s.key()) + unit,
                    (shift ? "Shift+F ability" : "F ability"),
                    "Default: " + s.def() + unit,
                    "Left click: +" + step,
                    "Right click: -" + step,
                    "Hold Shift for 4x steps"));
        }
        inv.setItem(BACK, button(Material.ARROW, "Back"));
        inv.setItem(RESET, button(Material.BARRIER, "Reset this weapon", "Puts its numbers back to default"));
    }

    private static ItemStack button(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name, NamedTextColor.YELLOW).decoration(TextDecoration.ITALIC, false));
        meta.lore(java.util.Arrays.stream(lore)
                .map(l -> (Component) Component.text(l, NamedTextColor.GRAY)
                        .decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta);
        return item;
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof Holder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p) || !p.hasPermission("legendary.admin")) return;
        if (event.getClickedInventory() != event.getInventory()) return;
        boolean left = event.getClick().isLeftClick(), right = event.getClick().isRightClick();
        if (!left && !right) return;
        int slot = event.getSlot();
        if (holder.weapon == null) {
            Weapon w = Weapon.of(plugin, event.getCurrentItem());
            if (w != null) Bukkit.getScheduler().runTask(plugin, () -> open(p, w));
            return;
        }
        if (slot == BACK) {
            Bukkit.getScheduler().runTask(plugin, () -> open(p, null));
            return;
        }
        if (slot == RESET) {
            for (Stats.Stat s : Stats.of(holder.weapon)) stats.set(holder.weapon, s, s.def());
            fill(holder);
            return;
        }
        for (Stats.Stat s : Stats.of(holder.weapon)) {
            if (slot(s) != slot) continue;
            double step = (s.isCooldown() ? 5 : 0.5) * (event.getClick().isShiftClick() ? 4 : 1);
            stats.set(holder.weapon, s, stats.get(holder.weapon, s.key()) + (left ? step : -step));
            fill(holder);
            p.playSound(p, org.bukkit.Sound.UI_BUTTON_CLICK, 0.6f, left ? 1.4f : 0.8f);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof Holder) event.setCancelled(true);
    }
}
