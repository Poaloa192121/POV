package me.legendary;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/** The altar, standing stones, rune circle and floating weapon of one ritual. */
final class Ritual {
    private static final int PILLARS = 8;

    private final LegendaryPlugin plugin;
    private final Weapon weapon;
    private final Location centre;
    private final List<ItemDisplay> all = new ArrayList<>();
    private final List<ItemDisplay> pillars = new ArrayList<>();
    private final List<ItemDisplay> shards = new ArrayList<>();
    private ItemDisplay circle, floating;

    Ritual(LegendaryPlugin plugin, Weapon weapon, Location centre) {
        this.plugin = plugin;
        this.weapon = weapon;
        this.centre = centre;
    }

    private ItemDisplay spawn(Location at, ItemStack item, float size) {
        ItemDisplay display = at.getWorld().spawn(at, ItemDisplay.class, d -> {
            d.setItemStack(item);
            d.setPersistent(false);
            d.setTeleportDuration(2);
            d.setInterpolationDuration(2);
            d.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                    new Vector3f(size), new Quaternionf()));
        });
        all.add(display);
        return display;
    }

    private ItemStack model(String name) {
        ItemStack item = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = item.getItemMeta();
        meta.setItemModel(new NamespacedKey("legendary", "ritual/" + weapon.id() + "_" + name));
        item.setItemMeta(meta);
        return item;
    }

    private static void pose(ItemDisplay d, Location at, float size, float spin) {
        d.teleport(at);
        d.setInterpolationDelay(0);
        d.setTransformation(new Transformation(new Vector3f(), new Quaternionf().rotationY(spin),
                new Vector3f(size), new Quaternionf()));
    }

    /** Runs the whole ritual, then calls done. */
    void start(Abilities abilities, BossBar bar, int ticks, Runnable done) {
        World world = centre.getWorld();
        for (int x = -1; x <= 1; x++)
            for (int z = -1; z <= 1; z++)
                world.addPluginChunkTicket((centre.getBlockX() >> 4) + x, (centre.getBlockZ() >> 4) + z, plugin);
        spawn(centre, model("altar"), 1.5f);
        circle = spawn(centre.clone().add(0, 0.05, 0), model("circle"), 0.1f);
        for (int i = 0; i < PILLARS; i++) pillars.add(spawn(centre.clone().add(0, -3, 0), model("pillar"), 1.5f));
        for (int i = 0; i < 6; i++) shards.add(spawn(centre.clone().add(0, 3, 0), model("pillar"), 0.3f));
        floating = spawn(centre.clone().add(0, 1, 0), weapon.item(plugin), 0.2f);
        for (ItemDisplay d : all) d.setBrightness(new Display.Brightness(15, 15));
        world.strikeLightningEffect(centre);
        world.playSound(centre, Sound.BLOCK_END_PORTAL_SPAWN, 2f, 0.6f);
        Color color = Color.fromRGB(weapon.color.value());
        String coords = centre.getBlockX() + ", " + (centre.getBlockY() - 1) + ", " + centre.getBlockZ();

        abilities.every(ticks, t -> {
            float done01 = (float) t / ticks;
            bar.progress(Math.max(0f, 1f - done01));
            if (t % 20 == 0) {
                int left = (ticks - t) / 20;
                bar.name(Component.text(weapon.title + " ritual: " + coords + "  ("
                        + left / 60 + ":" + String.format("%02d", left % 60) + ")", weapon.color));
            }
            if (t % 2 == 0) animate(t, ticks, color);
            return true;
        }, () -> {
            finish(abilities, color);
            done.run();
        });
    }

    private void animate(int t, int ticks, Color color) {
        World world = centre.getWorld();
        double intro = Math.min(1, t / 100.0);
        int left = ticks - t;
        double finale = left < 200 ? 1 - left / 200.0 : 0; // the last ten seconds
        double speed = 0.012 + 0.02 * t / ticks;
        double turn = t * speed + finale * finale * 25;
        double radius = 4.5 - finale * 2.8;

        pose(circle, centre.clone().add(0, 0.05, 0), (float) (4 * intro), (float) (-t * 0.01));
        double height = 2.6 + Math.sin(t * 0.05) * 0.3 + finale * 3;
        pose(floating, centre.clone().add(0, 1 + (height - 1) * intro, 0),
                (float) (0.2 + 1.8 * intro + finale), (float) (t * 0.06 + finale * finale * 30));

        for (int i = 0; i < pillars.size(); i++) {
            double a = turn + i * Math.PI * 2 / PILLARS;
            double bob = Math.sin(t * 0.06 + i) * 0.25 + finale * 1.5;
            Location at = centre.clone().add(Math.cos(a) * radius, -3 + 3.3 * intro + bob, Math.sin(a) * radius);
            pose(pillars.get(i), at, 1.5f, (float) -a);
            // a pulse of light runs from each stone to the weapon
            double p = ((t + i * 7) % 40) / 40.0;
            Location top = at.clone().add(0, 2.2, 0);
            org.bukkit.util.Vector line = centre.clone().add(0, height, 0).toVector().subtract(top.toVector());
            if (intro >= 1) Fx.glow(top.clone().add(line.multiply(p)), color, Color.WHITE, 3, 0.05);
        }
        for (int i = 0; i < shards.size(); i++) {
            double a = -t * 0.09 + i * Math.PI * 2 / shards.size();
            Location at = centre.clone().add(Math.cos(a) * 1.6, height + Math.sin(a * 2) * 0.6, Math.sin(a) * 1.6);
            pose(shards.get(i), at, (float) (0.3 * intro), (float) (t * 0.2));
        }

        if (t % 4 == 0) {
            for (double y = height + 1; y < height + 14; y += 0.8)
                Abilities.particle(centre.clone().add(0, y, 0), Particle.END_ROD, 1, 0.03);
            Fx.ring(centre.clone().add(0, 0.15, 0), radius, color, Color.BLACK);
            Abilities.particle(centre.clone().add(0, 1.2, 0), Particle.ENCHANT, 25, 2.5);
        }
        if (t % 100 == 0) Fx.ring(centre.clone().add(0, height, 0), 2.2, color, Color.WHITE);
        if (t % 100 == 50) world.playSound(centre, Sound.BLOCK_BEACON_AMBIENT, 2f, 0.6f);
        if (t % 1200 == 600) world.strikeLightningEffect(centre);
        if (finale > 0 && left % 20 < 2) {
            world.strikeLightningEffect(centre.clone().add((Math.random() - 0.5) * 8, 0, (Math.random() - 0.5) * 8));
            world.playSound(centre, Sound.BLOCK_NOTE_BLOCK_BELL, 3f, (float) (0.6 + finale * 1.2));
        }
    }

    private void finish(Abilities abilities, Color color) {
        World world = centre.getWorld();
        remove();
        Location top = centre.clone().add(0, 3, 0);
        world.strikeLightningEffect(centre);
        Abilities.particle(top, Particle.EXPLOSION_EMITTER, 1, 0);
        Fx.burst(top, color, Color.WHITE, Particle.FIREWORK);
        Fx.shockwave(abilities, centre, 10, color, Color.WHITE, Particle.END_ROD);
        world.playSound(centre, Sound.UI_TOAST_CHALLENGE_COMPLETE, 3f, 1f);
    }

    void remove() {
        all.forEach(ItemDisplay::remove);
        all.clear();
    }
}
