package me.legendary;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A custom creature made of item displays that use models from the resource pack. */
final class Rig {
    /** Offsets are in blocks from the feet. axisZ parts (wings) flap, others swing forwards and back. */
    private record Part(ItemDisplay display, double right, double up, double forward, boolean axisZ, boolean held) {}

    private static final Set<Rig> ALL = new HashSet<>();
    private final List<Part> parts = new ArrayList<>();
    private final float scale;

    private Rig(float scale) {
        this.scale = scale;
        ALL.add(this);
    }

    private void add(Plugin plugin, Location at, String model, double right, double up, double forward, boolean axisZ) {
        ItemStack item = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = item.getItemMeta();
        meta.setItemModel(new NamespacedKey("legendary", model));
        item.setItemMeta(meta);
        ItemDisplay display = at.getWorld().spawn(at, ItemDisplay.class, d -> {
            d.setItemStack(item);
            d.setPersistent(false);
            d.setTeleportDuration(2);
            d.setInterpolationDuration(2);
            d.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                    new Vector3f(scale), new Quaternionf()));
        });
        parts.add(new Part(display, right, up, forward, axisZ, false));
    }

    /** Parts in order: body, head, right arm, left arm, right leg, left leg, weapon. */
    static Rig boss(Plugin plugin, Weapon w, Location at) {
        float s = (float) plugin.getConfig().getDouble("boss-scale", 2.0);
        double px = s / 16.0;
        Rig rig = new Rig(s);
        String base = "boss/" + w.id() + "_";
        rig.add(plugin, at, base + "body", 0, 18 * px, 0, false);
        rig.add(plugin, at, base + "head", 0, 24 * px, 0, false);
        rig.add(plugin, at, base + "arm_right", 6.5 * px, 22.5 * px, 0, false);
        rig.add(plugin, at, base + "arm_left", -6.5 * px, 22.5 * px, 0, false);
        rig.add(plugin, at, base + "leg", 2.5 * px, 12 * px, 0, false);
        rig.add(plugin, at, base + "leg", -2.5 * px, 12 * px, 0, false);
        rig.add(plugin, at, w.id(), 6.5 * px, 22.5 * px, 0, false);
        Part sword = rig.parts.remove(6);
        rig.parts.add(new Part(sword.display, sword.right, sword.up, sword.forward, false, true));
        return rig;
    }

    /** Parts in order: body, head, right wing, left wing, tail. */
    static Rig dragon(Plugin plugin, Location at) {
        Rig rig = new Rig(3f);
        double px = 3 / 16.0;
        rig.add(plugin, at, "dragon/body", 0, 0, 0, false);
        rig.add(plugin, at, "dragon/head", 0, 1 * px, 11 * px, false);
        rig.add(plugin, at, "dragon/wing_right", 4 * px, 2 * px, 3 * px, true);
        rig.add(plugin, at, "dragon/wing_left", -4 * px, 2 * px, 3 * px, true);
        rig.add(plugin, at, "dragon/tail", 0, 0, -11 * px, false);
        return rig;
    }

    void update(Location base, float yaw, double[] angles) {
        update(base, yaw, angles, 1f, 0f);
    }

    /** size shrinks or grows the whole creature; headTurn is degrees the second part is turned. */
    void update(Location base, float yaw, double[] angles, float size, float headTurn) {
        double rad = Math.toRadians(yaw);
        double fx = -Math.sin(rad), fz = Math.cos(rad), rx = -Math.cos(rad), rz = -Math.sin(rad);
        boolean biped = parts.size() == 7 && parts.get(6).held;
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            double up = part.up, forward = part.forward;
            float partScale = scale * size;
            Quaternionf turn;
            if (part.held) {
                // the fist is 10 pixels down the right arm; the weapon's grip sits in it
                double px = scale / 16.0, arm = angles[2], blade = 0.9 + angles[i] * 0.8;
                partScale = scale * size * 0.75f;
                double grip = 0.19 * partScale; // model centre is this far above the handle
                up += -10 * px * Math.cos(arm) + grip * Math.cos(blade) / size;
                forward += 10 * px * Math.sin(arm) + grip * Math.sin(blade) / size;
                turn = new Quaternionf().rotationX((float) blade).rotateY((float) (Math.PI / 2));
            } else if (part.axisZ) {
                turn = new Quaternionf().rotationZ((float) angles[i]);
            } else {
                // for arms a positive angle means "raise forwards"
                double a = biped && (i == 2 || i == 3) ? -angles[i] : angles[i];
                turn = new Quaternionf().rotationX((float) a);
            }
            Location at = base.clone().add((rx * part.right + fx * forward) * size, up * size,
                    (rz * part.right + fz * forward) * size);
            at.setYaw(i == 1 ? yaw + headTurn : yaw);
            at.setPitch(0);
            part.display.teleport(at);
            part.display.setInterpolationDelay(0);
            part.display.setTransformation(new Transformation(new Vector3f(), turn,
                    new Vector3f(partScale), new Quaternionf()));
        }
    }

    void remove() {
        parts.forEach(p -> p.display.remove());
        ALL.remove(this);
    }

    static void removeAll() {
        new ArrayList<>(ALL).forEach(Rig::remove);
    }
}
