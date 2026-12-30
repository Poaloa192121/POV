package me.legendary;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.Input;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/** Every power. Casters can be players or bosses. All damage is in half-hearts (2 = 1 heart). */
public class Abilities {
    private final LegendaryPlugin plugin;
    final Map<UUID, Long> frozen = new HashMap<>();
    final Map<UUID, Long> doubleDamage = new HashMap<>();
    final Map<UUID, Long> noFall = new HashMap<>();
    final Map<UUID, Integer> jumps = new HashMap<>();      // Sever Smash double jumps left
    final Map<UUID, Long> jumpsUntil = new HashMap<>();
    final Set<UUID> smashing = new HashSet<>();            // double jumped and not landed yet
    final Map<UUID, Charges> charges = new HashMap<>();
    final Map<UUID, Pig> mounts = new HashMap<>();
    final Set<Entity> temporary = new HashSet<>();
    private final Set<UUID> aiDisabled = new HashSet<>();

    final Stats stats;
    boolean dealing; // true while an ability is hurting someone, so melee bonus isn't added
    LivingEntity probing;
    boolean accepted;
    /** Bosses: how much each half-heart of damage is shrunk, which gives them a huge health pool. */
    final Map<UUID, Double> toughness = new HashMap<>();

    Abilities(LegendaryPlugin plugin) {
        this.plugin = plugin;
        this.stats = new Stats(plugin);
    }

    static final class Charges {
        final Weapon weapon;
        final Deque<ItemDisplay> orbs = new ArrayDeque<>();
        long lastShot;
        Charges(Weapon weapon) { this.weapon = weapon; }
    }

    // ---------- helpers ----------

    /** Runs every tick until the predicate returns false or time runs out. */
    void every(int ticks, IntPredicate body, Runnable end) {
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (t >= ticks || !body.test(t++)) {
                    cancel();
                    if (end != null) end.run();
                }
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    static void particle(Location at, Particle p, int count, double spread) {
        // Some particles require a data value in newer versions
        Object data = p.getDataType() == Float.class ? Float.valueOf(1f)
                : p.getDataType() == Color.class ? Color.PURPLE : null;
        at.getWorld().spawnParticle(p, at, count, spread, spread, spread, 0.01, data);
    }

    static void dust(Location at, Color color, int count, double spread) {
        at.getWorld().spawnParticle(Particle.DUST, at, count, spread, spread, spread, 0,
                new Particle.DustOptions(color, 1.6f));
    }

    private static Vector blend(Vector from, Vector to, double amount) {
        return from.clone().multiply(1 - amount).add(to.clone().multiply(amount));
    }

    boolean isEnemy(LivingEntity caster, Entity other) {
        if (!(other instanceof LivingEntity) || other.equals(caster) || other instanceof ArmorStand || other.isDead())
            return false;
        if (other.equals(mounts.get(caster.getUniqueId()))) return false;
        if (other instanceof Player p) {
            if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) return false;
            return !(caster instanceof Player c && plugin.isTrusted(c.getUniqueId(), p.getUniqueId()));
        }
        return caster instanceof Player; // bosses only hurt players
    }

    List<LivingEntity> enemies(LivingEntity caster, Location center, double radius) {
        List<LivingEntity> list = new ArrayList<>();
        for (Entity e : center.getWorld().getNearbyEntities(center, radius, radius, radius))
            if (isEnemy(caster, e) && e.getLocation().distanceSquared(center) <= radius * radius)
                list.add((LivingEntity) e);
        return list;
    }

    /**
     * Ability damage. By default the number is what the target really loses, so Protection IV diamond
     * doesn't soak it up. Shields, PvP-off areas and creative mode still block it.
     */
    void hurt(LivingEntity caster, LivingEntity target, double amount) {
        if (amount <= 0 || target.isDead()) return;
        if (doubleDamage.getOrDefault(caster.getUniqueId(), 0L) > System.currentTimeMillis()) amount *= 1.5;
        boolean pierce = plugin.getConfig().getBoolean("abilities-ignore-armour", true);
        target.setNoDamageTicks(0); // so rapid shots all register
        dealing = true;
        probing = target;
        accepted = false;
        try {
            target.damage(pierce ? 0.01 : amount, caster);
        } finally {
            dealing = false;
            probing = null;
        }
        if (!accepted) return;
        if (target instanceof Player player) wearArmour(player, amount / 2);
        if (pierce) trueDamage(caster, target, amount);
    }

    /** Ability hits chew through armour: more hearts of damage, more durability lost on every piece. */
    private void wearArmour(Player target, double hearts) {
        int points = (int) Math.round(hearts * plugin.getConfig().getDouble("armour-wear-per-heart", 6));
        if (points <= 0) return;
        for (EquipmentSlot slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST,
                EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            ItemStack piece = target.getInventory().getItem(slot);
            if (piece != null && piece.getType().getMaxDurability() > 0) target.damageItemStack(slot, points);
        }
    }

    /** Ignores armour and enchantments. Golden hearts are used up first and totems still work. */
    void trueDamage(LivingEntity caster, LivingEntity target, double amount) {
        if (target.isDead()) return;
        amount *= toughness.getOrDefault(target.getUniqueId(), 1.0);
        double golden = target.getAbsorptionAmount();
        if (golden > 0) {
            double used = Math.min(golden, amount);
            target.setAbsorptionAmount(golden - used);
            amount -= used;
        }
        if (target.getHealth() > amount) {
            target.setHealth(target.getHealth() - amount);
            target.playHurtAnimation(0);
        } else {
            target.setNoDamageTicks(0);
            dealing = true;
            try {
                target.damage(10000, DamageSource.builder(DamageType.MAGIC).withCausingEntity(caster)
                        .withDirectEntity(caster).build());
            } finally {
                dealing = false;
            }
        }
    }

    private ItemDisplay display(Location at, ItemStack stack, float size) {
        ItemDisplay d = at.getWorld().spawn(at, ItemDisplay.class, e -> {
            e.setItemStack(stack);
            e.setPersistent(false);
            e.setBillboard(Display.Billboard.CENTER);
            e.setTeleportDuration(2);
            e.setInterpolationDuration(2);
            var tr = e.getTransformation();
            tr.getScale().set(size); // sized before the first frame, so nothing pops
            e.setTransformation(tr);
        });
        temporary.add(d);
        return d;
    }

    private void discard(Entity e) {
        temporary.remove(e);
        e.remove();
    }

    // ---------- textured effects (models in the resource pack) ----------

    /** An item using one of the effect models. */
    static ItemStack fx(String name) {
        ItemStack item = new ItemStack(Material.NETHERITE_SWORD);
        var meta = item.getItemMeta();
        meta.setItemModel(new NamespacedKey("legendary", "fx/" + name));
        item.setItemMeta(meta);
        return item;
    }

    private ItemDisplay prop(Location at, String name, float size) {
        Location flat = at.clone();
        flat.setYaw(0);
        flat.setPitch(0);
        ItemDisplay d = display(flat, fx(name), size);
        d.setBillboard(Display.Billboard.FIXED);
        d.setBrightness(new Display.Brightness(15, 15));
        d.setInterpolationDuration(2);
        return d;
    }

    private static void pose(ItemDisplay d, Quaternionf turn, float width, float height) {
        d.setInterpolationDelay(0);
        d.setTransformation(new Transformation(new Vector3f(), turn, new Vector3f(width, height, width),
                new Quaternionf()));
    }

    /** 0 to 1, fast at first and gently settling. */
    private static double ease(double x) {
        double left = 1 - Math.max(0, Math.min(1, x));
        return 1 - left * left * left;
    }

    /** A spinning ground decal that grows out to the radius. */
    void disc(Location at, String name, double radius, int ticks) {
        ItemDisplay d = prop(at.clone().add(0, 0.08 + Math.random() * 0.04, 0), name, 0.1f);
        float full = (float) (radius * 2 / 3);
        every(ticks, t -> {
            float grow = (float) (ease((t + 1) / 8.0) * ease((ticks - t) / 7.0));
            pose(d, new Quaternionf().rotationY(t * 0.12f), full * grow, 1f);
            return true;
        }, () -> discard(d));
    }

    /** Something that bursts up out of the ground, then sinks back. */
    void sprout(Location at, String name, float size, int ticks) {
        ItemDisplay d = prop(at, name, 0.1f);
        float turn = (float) (Math.random() * Math.PI * 2);
        every(ticks, t -> {
            double grow = ease((t + 1) / 7.0) * ease((ticks - t) / 7.0);
            float wide = (float) (size * (0.4 + 0.6 * grow));
            pose(d, new Quaternionf().rotationY(turn), wide, (float) (size * grow));
            return true;
        }, () -> discard(d));
    }

    /** Keeps a model on a creature, for example ice or vines around someone who is stuck. */
    void cling(LivingEntity target, String name, float size, int ticks, float spin) {
        ItemDisplay d = prop(target.getLocation(), name, size);
        every(ticks, t -> {
            if (target.isDead() || !target.isValid()) return false;
            Location at = target.getLocation();
            at.setYaw(0);
            at.setPitch(0);
            d.teleport(at);
            pose(d, new Quaternionf().rotationY(t * spin), size, size);
            return true;
        }, () -> discard(d));
    }

    /** A thick vine made of model pieces that can be redrawn every tick. */
    private final class Rope {
        private final List<ItemDisplay> pieces = new ArrayList<>();

        Rope(Location at) {
            for (int i = 0; i < 34; i++) {
                ItemDisplay d = display(at, fx("vine_segment"), 0f);
                d.setBillboard(Display.Billboard.FIXED);
                pieces.add(d);
            }
        }

        /** part is how much of the way the tip has got, from 0 to 1. */
        void draw(Location from, Location to, double part, int tick) {
            Vector line = to.toVector().subtract(from.toVector());
            double length = Math.min(line.length(), pieces.size()) * part;
            if (line.lengthSquared() < 0.01) length = 0;
            else line.normalize();
            for (int i = 0; i < pieces.size(); i++) {
                ItemDisplay d = pieces.get(i);
                boolean show = i < length;
                float size = show ? 1f : 0f;
                if (show) {
                    Location at = from.clone().add(line.clone().multiply(i + 0.5));
                    at.setDirection(line);
                    d.teleport(at);
                    if (i % 3 == 0 && tick % 2 == 0) Fx.glow(at, Color.LIME, Color.fromRGB(30, 110, 20), 1, 0.15);
                }
                d.setInterpolationDelay(0);
                d.setTransformation(new Transformation(new Vector3f(), new Quaternionf().rotationZ(i * 0.7f),
                        new Vector3f(1.7f * size, 1.7f * size, size), new Quaternionf()));
            }
        }

        void remove() { pieces.forEach(Abilities.this::discard); }
    }

    /** A projectile: flies from the caster's eyes and calls onHit for the first enemy it touches. */
    void bolt(LivingEntity caster, Vector aim, double speed, double range, ItemStack look,
              Consumer<Location> trail, Consumer<LivingEntity> onHit) {
        Vector dir = aim.clone().normalize();
        Location pos = caster.getEyeLocation().add(dir);
        ItemDisplay visual = null;
        boolean pointed = false; // spikes aim forwards, orbs and the scythe face the viewer and spin
        if (look != null) {
            var model = look.getItemMeta().getItemModel();
            pointed = model != null && model.getKey().endsWith("spike");
            pos.setDirection(dir);
            visual = display(pos, look, 1.2f);
            visual.setBrightness(new Display.Brightness(15, 15));
            visual.setInterpolationDuration(2);
            if (pointed) visual.setBillboard(Display.Billboard.FIXED);
        }
        ItemDisplay shown = visual;
        float spin = pointed ? 0.5f : 0.9f;
        int life = (int) Math.ceil(range / speed);
        every(life, t -> {
            World w = pos.getWorld();
            RayTraceResult hit = w.rayTrace(pos, dir, speed, FluidCollisionMode.NEVER, true, 0.4,
                    e -> isEnemy(caster, e));
            if (hit != null) {
                if (hit.getHitEntity() instanceof LivingEntity target) onHit.accept(target);
                trail.accept(hit.getHitPosition().toLocation(w));
                return false;
            }
            pos.add(dir.clone().multiply(speed));
            trail.accept(pos);
            if (shown != null) {
                shown.teleport(pos);
                pose(shown, new Quaternionf().rotationZ(t * spin), 1.2f, 1.2f);
            }
            return true;
        }, () -> { if (shown != null) discard(shown); });
    }

    /** Drags everyone within 15 blocks to the caster, then detonates. No blocks are broken. */
    void paladin(LivingEntity caster, double damage) {
        List<LivingEntity> pulled = enemies(caster, caster.getLocation(), 15);
        caster.getWorld().playSound(caster.getLocation(), Sound.ITEM_TRIDENT_THUNDER, 1.5f, 0.6f);
        disc(caster.getLocation(), "shock_ring", 15, 16);
        every(16, t -> {
            Location at = caster.getLocation();
            for (LivingEntity e : pulled) {
                if (e.isDead() || !e.getWorld().equals(at.getWorld())) continue;
                Vector to = at.toVector().subtract(e.getLocation().toVector());
                if (to.lengthSquared() > 6) e.setVelocity(blend(e.getVelocity(), to.normalize().multiply(1.1).setY(0.25), 0.55));
                Fx.glow(e.getLocation().add(0, 1, 0), Color.YELLOW, Color.WHITE, 4, 0.3);
            }
            Fx.ring(at.clone().add(0, 0.3, 0), 15 * (1 - t / 16.0), Color.YELLOW, Color.WHITE);
            return !caster.isDead();
        }, () -> {
            if (caster.isDead()) return;
            Location at = caster.getLocation();
            particle(at.clone().add(0, 1, 0), Particle.EXPLOSION_EMITTER, 1, 0);
            Fx.burst(at.clone().add(0, 1, 0), Color.YELLOW, Color.WHITE, Particle.END_ROD);
            disc(at, "heal_circle", 7, 20);
            at.getWorld().playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 2f, 0.8f);
            at.getWorld().playSound(at, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 2f, 0.8f);
            for (LivingEntity e : pulled) {
                if (e.isDead() || !e.getWorld().equals(at.getWorld())
                        || e.getLocation().distanceSquared(at) > 15 * 15) continue;
                hurt(caster, e, damage);
                Vector away = e.getLocation().toVector().subtract(at.toVector()).setY(0);
                if (away.lengthSquared() > 0.01) e.setVelocity(away.normalize().multiply(0.9).setY(0.6));
            }
        });
    }

    void severSmash(Player p) {
        jumps.put(p.getUniqueId(), 3);
        jumpsUntil.put(p.getUniqueId(), System.currentTimeMillis() + 30000);
        p.getWorld().playSound(p.getLocation(), Sound.ITEM_MACE_SMASH_AIR, 1.5f, 1.2f);
        Fx.ring(p.getLocation().add(0, 0.3, 0), 2, Color.YELLOW, Color.WHITE);
        p.sendActionBar(net.kyori.adventure.text.Component.text("Press jump in the air: 3 double jumps",
                net.kyori.adventure.text.format.NamedTextColor.YELLOW));
    }

    int jumpsLeft(Player p) {
        return jumpsUntil.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis()
                ? jumps.getOrDefault(p.getUniqueId(), 0) : 0;
    }

    void doubleJump(Player p) {
        int left = jumpsLeft(p);
        if (left <= 0) return;
        jumps.put(p.getUniqueId(), left - 1);
        smashing.add(p.getUniqueId());
        Vector forward = p.getLocation().getDirection().setY(0);
        if (forward.lengthSquared() > 0.01) forward.normalize().multiply(0.55);
        p.setVelocity(forward.setY(1.0));
        p.setFallDistance(0);
        noFall.put(p.getUniqueId(), System.currentTimeMillis() + 10000);
        particle(p.getLocation(), Particle.CLOUD, 25, 0.5);
        Fx.ring(p.getLocation(), 1.5, Color.YELLOW, Color.WHITE);
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_BREEZE_JUMP, 1.2f, 1f);
    }

    void freeze(LivingEntity target, int ticks) {
        UUID id = target.getUniqueId();
        if (toughness.containsKey(id)) return; // bosses can't be frozen
        long until = System.currentTimeMillis() + ticks * 50L;
        frozen.put(id, until);
        if (target instanceof Mob mob && mob.hasAI()) {
            mob.setAI(false);
            aiDisabled.add(id);
        }
        every(ticks, t -> !target.isDead() && frozen.containsKey(id), () -> {
            if (frozen.getOrDefault(id, 0L) > until) return; // a newer freeze is running
            frozen.remove(id);
            if (aiDisabled.remove(id) && target instanceof Mob mob) mob.setAI(true);
        });
    }

    boolean isFrozen(Entity e) { return frozen.getOrDefault(e.getUniqueId(), 0L) > System.currentTimeMillis(); }

    /** Hurts each enemy the caster flies through, once. */
    void sweep(LivingEntity caster, int ticks, double amount) {
        Set<UUID> hit = new HashSet<>();
        every(ticks, t -> {
            for (LivingEntity e : enemies(caster, caster.getLocation(), 2.8)) {
                if (!hit.add(e.getUniqueId())) continue;
                hurt(caster, e, amount);
                particle(e.getLocation().add(0, 1, 0), Particle.SWEEP_ATTACK, 3, 0.4);
            }
            return !caster.isDead();
        }, null);
    }

    // ---------- Life Staff ----------

    void heal(Player caster) {
        every(100, t -> {
            if (!caster.isOnline() || caster.isDead()) return false;
            if (t % 20 != 0) return true;
            for (Player p : caster.getWorld().getPlayers()) {
                boolean ally = p.equals(caster) || plugin.isTrusted(caster.getUniqueId(), p.getUniqueId());
                if (!ally || p.isDead() || p.getLocation().distanceSquared(caster.getLocation()) > 100) continue;
                double max = p.getAttribute(Attribute.MAX_HEALTH).getValue();
                p.setHealth(Math.min(max, p.getHealth() + 2 * stats.get(Weapon.LIFE_STAFF, "heal-shift")));
                particle(p.getLocation().add(0, 2.2, 0), Particle.HEART, 3, 0.3);
                particle(p.getLocation().add(0, 1, 0), Particle.HAPPY_VILLAGER, 12, 0.6);
                Fx.shockwave(this, p.getLocation(), 1.6, Color.LIME, Color.YELLOW, Particle.END_ROD);
                disc(p.getLocation(), "heal_circle", 1.8, 19);
            }
            return true;
        }, null);
    }

    // ---------- Blazebringer ----------

    void inferno(LivingEntity caster) {
        Location c = caster.getLocation();
        c.getWorld().playSound(c, Sound.ENTITY_BLAZE_SHOOT, 2f, 0.6f);
        Fx.shockwave(this, c, 6, Color.ORANGE, Color.RED, Particle.FLAME);
        disc(c, "fire_ring", 6, 30);
        for (int i = 0; i < 12; i++) {
            double ang = i * Math.PI / 6, r = i % 2 == 0 ? 4.8 : 2.8;
            sprout(c.clone().add(Math.cos(ang) * r, 0, Math.sin(ang) * r), "flame_pillar", 1.8f, 24);
        }
        particle(c.clone().add(0, 1, 0), Particle.LAVA, 40, 2);
        particle(c.clone().add(0, 1, 0), Particle.LARGE_SMOKE, 30, 2);
        every(15, t -> {
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4 + t * 0.35;
                particle(c.clone().add(Math.cos(a) * 3.5, t * 0.22, Math.sin(a) * 3.5), Particle.FLAME, 4, 0.12);
            }
            return true;
        }, null);
        for (LivingEntity e : enemies(caster, c, 6)) {
            e.setFireTicks(60);
            hurt(caster, e, stats.damage(caster, Weapon.BLAZEBRINGER, "damage-shift"));
        }
    }

    void fireball(LivingEntity caster, Vector aim) {
        caster.getWorld().playSound(caster.getLocation(), Sound.ITEM_FIRECHARGE_USE, 2f, 0.8f);
        bolt(caster, aim, 1.2, 40, fx("fire_orb"),
                at -> {
                    Fx.streak(at, aim, Color.YELLOW, Color.RED, 0.6);
                    particle(at, Particle.FLAME, 14, 0.2);
                    particle(at, Particle.LARGE_SMOKE, 2, 0.1);
                },
                e -> {
                    hurt(caster, e, stats.damage(caster, Weapon.BLAZEBRINGER, "damage-f"));
                    e.setFireTicks(60);
                    disc(e.getLocation(), "fire_ring", 2.5, 16);
                    sprout(e.getLocation(), "flame_pillar", 2.2f, 16);
                    Fx.burst(e.getLocation().add(0, 1, 0), Color.ORANGE, Color.RED, Particle.LAVA);
                });
    }

    // ---------- shared charge system (Frostbite spikes, Trident water) ----------

    void summonCharges(LivingEntity caster, Weapon weapon, int count, Material look, int lifeTicks) {
        clearCharges(caster.getUniqueId());
        Charges c = new Charges(weapon);
        for (int i = 0; i < count; i++)
            c.orbs.add(display(caster.getEyeLocation(),
                    fx(weapon == Weapon.FROSTBITE ? "ice_spike" : "water_orb"), 0.7f));
        charges.put(caster.getUniqueId(), c);
        every(lifeTicks, t -> {
            if (caster.isDead() || charges.get(caster.getUniqueId()) != c || c.orbs.isEmpty()) return false;
            int i = 0;
            for (ItemDisplay orb : c.orbs) {
                double a = t * 0.1 + i++ * Math.PI * 2 / count;
                Location at = caster.getLocation().add(Math.cos(a) * 1.2, 1.6 + Math.sin(t * 0.15 + i) * 0.12,
                        Math.sin(a) * 1.2);
                orb.teleport(at);
                particle(at, weapon == Weapon.FROSTBITE ? Particle.SNOWFLAKE : Particle.SPLASH, 2, 0.1);
                Fx.glow(at, weapon == Weapon.FROSTBITE ? Color.WHITE : Color.AQUA,
                        weapon == Weapon.FROSTBITE ? Color.AQUA : Color.BLUE, 3, 0.15);
            }
            return true;
        }, () -> { if (charges.get(caster.getUniqueId()) == c) clearCharges(caster.getUniqueId()); });
    }

    void clearCharges(UUID id) {
        Charges c = charges.remove(id);
        if (c != null) c.orbs.forEach(this::discard);
    }

    void fireCharge(LivingEntity caster, Vector aim) {
        Charges c = charges.get(caster.getUniqueId());
        if (c == null || System.currentTimeMillis() - c.lastShot < 300) return;
        ItemDisplay orb = c.orbs.poll();
        if (orb == null) return;
        c.lastShot = System.currentTimeMillis();
        discard(orb);
        boolean ice = c.weapon == Weapon.FROSTBITE;
        caster.getWorld().playSound(caster.getLocation(),
                ice ? Sound.BLOCK_GLASS_BREAK : Sound.ENTITY_PLAYER_SPLASH, 1.5f, 1.4f);
        bolt(caster, aim, 1.5, 35, fx(ice ? "ice_spike" : "water_orb"),
                at -> {
                    Fx.streak(at, aim, ice ? Color.WHITE : Color.AQUA, ice ? Color.AQUA : Color.BLUE, 0.35);
                    particle(at, ice ? Particle.SNOWFLAKE : Particle.SPLASH, 10, 0.15);
                },
                e -> {
                    hurt(caster, e, ice ? stats.damage(caster, Weapon.FROSTBITE, "damage-f")
                            : stats.damage(caster, Weapon.TRINITY_TRIDENT, "damage-shift"));
                    if (ice) sprout(e.getLocation(), "ice_cluster", 0.8f, 20);
                    else disc(e.getLocation(), "wind_ring", 1.8, 12);
                    Fx.burst(e.getLocation().add(0, 1, 0), ice ? Color.WHITE : Color.AQUA, Color.BLUE,
                            ice ? Particle.ITEM_SNOWBALL : Particle.BUBBLE_POP);
                });
    }

    // ---------- Wind Whip ----------

    void gale(LivingEntity caster) {
        Location c = caster.getLocation();
        c.getWorld().playSound(c, Sound.ENTITY_BREEZE_SHOOT, 2f, 0.7f);
        particle(c.clone().add(0, 1, 0), Particle.GUST, 20, 3);
        Fx.shockwave(this, c, 6, Color.WHITE, Color.TEAL, Particle.CLOUD);
        disc(c, "wind_ring", 6, 24);
        disc(c.clone().add(0, 0.9, 0), "wind_ring", 4, 22);
        disc(c.clone().add(0, 1.8, 0), "wind_ring", 2.5, 20);
        for (LivingEntity e : enemies(caster, c, 6)) {
            Vector away = e.getLocation().toVector().subtract(c.toVector()).setY(0);
            if (away.lengthSquared() < 0.01) away = new Vector(1, 0, 0);
            hurt(caster, e, stats.damage(caster, Weapon.WIND_WHIP, "damage-shift"));
            e.setVelocity(away.normalize().multiply(1.4).setY(0.5)); // about 10 blocks
        }
    }

    void dash(Player caster) {
        sweep(caster, 20, stats.damage(caster, Weapon.WIND_WHIP, "damage-f"));
        noFall.put(caster.getUniqueId(), System.currentTimeMillis() + 6000);
        caster.setVelocity(caster.getEyeLocation().getDirection().multiply(1.5));
        caster.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 80, 2));
        particle(caster.getLocation(), Particle.CLOUD, 30, 0.4);
        every(20, t -> {
            Location at = caster.getLocation().add(0, 1, 0);
            Fx.streak(at, caster.getLocation().getDirection(), Color.WHITE, Color.TEAL, 0.9);
            particle(at, Particle.CLOUD, 4, 0.2);
            if (t % 4 == 0) disc(at, "wind_ring", 1.4, 8);
            return caster.isOnline();
        }, null);
    }

    // ---------- Earth Blade ----------

    void vines(LivingEntity caster) {
        for (LivingEntity e : enemies(caster, caster.getLocation(), 8)) {
            hurt(caster, e, stats.damage(caster, Weapon.EARTH_BLADE, "damage-shift"));
            freeze(e, 80);
            e.addPotionEffect(new PotionEffect(PotionEffectType.POISON, 100, 1));
            cling(e, "vine", 1.5f, 80, 0f);
            every(80, t -> {
                if (t % 5 == 0) for (double y = 0; y < 2; y += 0.3)
                    Fx.glow(e.getLocation().add(Math.cos(y * 5 + t * 0.1) * 0.7, y, Math.sin(y * 5 + t * 0.1) * 0.7),
                            Color.LIME, Color.fromRGB(30, 90, 20), 1, 0);
                return !e.isDead();
            }, null);
        }
        caster.getWorld().playSound(caster.getLocation(), Sound.BLOCK_VINE_BREAK, 2f, 0.6f);
        Fx.shockwave(this, caster.getLocation(), 8, Color.LIME, Color.fromRGB(90, 60, 20), Particle.HAPPY_VILLAGER);
        disc(caster.getLocation(), "vine_circle", 8, 40);
    }

    /**
     * Aim at an enemy to drag them to you, or at a block to swing yourself there.
     * Returns false if nothing is within 30 blocks, so no cooldown is used.
     */
    boolean vinePull(Player caster) {
        Location eye = caster.getEyeLocation();
        Vector look = eye.getDirection();
        World world = caster.getWorld();
        boolean everyone = "players".equalsIgnoreCase(plugin.getConfig().getString("earthblade-pull"));
        RayTraceResult block = world.rayTraceBlocks(eye, look, 30, FluidCollisionMode.NEVER, true);
        double reach = block == null ? 30 : block.getHitPosition().distance(eye.toVector());
        RayTraceResult entity = everyone ? null
                : world.rayTraceEntities(eye, look, reach, 0.9, e -> isEnemy(caster, e));
        double damage = stats.damage(caster, Weapon.EARTH_BLADE, "damage-f");
        world.playSound(eye, Sound.ENTITY_FISHING_BOBBER_THROW, 2f, 0.5f);

        if (entity != null && entity.getHitEntity() instanceof LivingEntity target) {
            drag(caster, target, damage);
            return true;
        }
        if (block == null || block.getHitBlockFace() == null) return false;
        Location goal = block.getHitPosition().toLocation(world)
                .add(block.getHitBlockFace().getDirection().multiply(0.7));
        if (block.getHitBlockFace().getModY() == 0) goal.add(0, 0.8, 0); // clear the ledge
        List<LivingEntity> pulled = everyone ? enemies(caster, caster.getLocation(), 30) : List.of(caster);
        for (LivingEntity e : pulled) {
            if (everyone) hurt(caster, e, damage);
            swing(caster, e, goal, everyone ? 0 : damage);
        }
        return true;
    }

    /** The vine flies out, bites into the block, then reels the passenger in. */
    private void swing(Player caster, LivingEntity passenger, Location goal, double damage) {
        Rope rope = new Rope(passenger.getLocation().add(0, 1, 0));
        Set<UUID> hit = new HashSet<>();
        Location[] last = {passenger.getLocation()};
        int[] stuck = {0};
        boolean[] arrived = {false};
        every(50, t -> {
            if (passenger.isDead() || !passenger.getWorld().equals(goal.getWorld())) return false;
            Location body = passenger.getLocation().add(0, 1, 0);
            if (t < 5) { // shooting out
                rope.draw(body, goal, (t + 1) / 5.0, t);
                return true;
            }
            if (t == 5) {
                goal.getWorld().playSound(goal, Sound.BLOCK_ROOTED_DIRT_BREAK, 2f, 0.6f);
                sprout(goal.clone().subtract(0, 0.5, 0), "vine", 1.2f, 20);
            }
            rope.draw(body, goal, 1, t);
            Vector toGoal = goal.toVector().subtract(passenger.getLocation().toVector());
            double distance = toGoal.length();
            if (distance < 1.8) {
                arrived[0] = true;
                return false;
            }
            if (passenger instanceof Player p && p.isSneaking() && t > 8) return false; // let go early
            Vector speed = toGoal.normalize().multiply(Math.max(0.7, Math.min(1.9, distance * 0.3)));
            Location here = passenger.getLocation();
            stuck[0] = here.distanceSquared(last[0]) < 0.04 ? stuck[0] + 1 : 0;
            last[0] = here;
            if (stuck[0] > 3) speed.setY(Math.max(speed.getY(), 0.7)); // climb over whatever is in the way
            passenger.setVelocity(blend(passenger.getVelocity(), speed, 0.65));
            noFall.put(passenger.getUniqueId(), System.currentTimeMillis() + 6000);
            if (damage > 0) for (LivingEntity e : enemies(caster, here, 2.8))
                if (hit.add(e.getUniqueId())) hurt(caster, e, damage);
            return true;
        }, () -> {
            rope.remove();
            if (!arrived[0]) return;
            passenger.setVelocity(new Vector(0, 0.55, 0)); // hop up onto the spot
            disc(goal, "vine_circle", 3.5, 16);
            goal.getWorld().playSound(goal, Sound.ENTITY_PLAYER_ATTACK_KNOCKBACK, 1.5f, 0.7f);
            if (damage > 0) for (LivingEntity e : enemies(caster, goal, 3.5))
                if (hit.add(e.getUniqueId())) hurt(caster, e, damage);
        });
    }

    /** Lashes an enemy, hauls them in front of you and roots them for a moment. */
    private void drag(Player caster, LivingEntity target, double damage) {
        Rope rope = new Rope(caster.getLocation().add(0, 1, 0));
        boolean boss = toughness.containsKey(target.getUniqueId());
        every(40, t -> {
            if (caster.isDead() || target.isDead() || !caster.getWorld().equals(target.getWorld())) return false;
            Location from = caster.getLocation().add(0, 1.1, 0);
            Location to = target.getLocation().add(0, 1, 0);
            rope.draw(from, to, Math.min(1, (t + 1) / 4.0), t);
            if (t < 4) return true;
            if (t == 4) {
                hurt(caster, target, damage);
                cling(target, "vine", 1.5f, 40, 0.1f);
                target.getWorld().playSound(to, Sound.BLOCK_ROOTED_DIRT_BREAK, 2f, 0.6f);
            }
            if (boss) return t < 14; // bosses are too heavy to move
            Vector back = from.toVector().subtract(to.toVector());
            double distance = back.length();
            if (distance < 3) {
                target.setVelocity(new Vector());
                freeze(target, 30);
                disc(target.getLocation(), "vine_circle", 2, 30);
                return false;
            }
            Vector speed = back.normalize().multiply(Math.min(1.6, distance * 0.28));
            speed.setY(speed.getY() + 0.15);
            target.setVelocity(blend(target.getVelocity(), speed, 0.65));
            noFall.put(target.getUniqueId(), System.currentTimeMillis() + 6000);
            return true;
        }, rope::remove);
    }

    // ---------- Void Scythe ----------

    void voidBurst(LivingEntity caster, Vector aim) {
        caster.getWorld().playSound(caster.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 2f, 0.5f);
        disc(caster.getLocation(), "void_ring", 2.2, 20);
        bolt(caster, aim, 1.0, 25, fx("void_orb"), at -> {
                    Fx.streak(at, aim, Color.FUCHSIA, Color.PURPLE, 0.8);
                    Fx.glow(at, Color.PURPLE, Color.BLACK, 15, 0.3);
                    particle(at, Particle.REVERSE_PORTAL, 10, 0.2);
                },
                e -> {
                    hurt(caster, e, stats.damage(caster, Weapon.VOID_SCYTHE, "damage-shift"));
                    disc(e.getLocation(), "void_ring", 3, 20);
                    Fx.burst(e.getLocation().add(0, 1, 0), Color.FUCHSIA, Color.PURPLE, Particle.WITCH);
                });
    }

    void scytheThrow(LivingEntity caster, Vector aim) {
        bolt(caster, aim, 1.1, 30, Weapon.VOID_SCYTHE.item(plugin),
                at -> {
                    Fx.streak(at, aim, Color.PURPLE, Color.BLACK, 0.7);
                    particle(at, Particle.SWEEP_ATTACK, 1, 0);
                    particle(at, Particle.WITCH, 4, 0.2);
                },
                e -> {
                    hurt(caster, e, stats.damage(caster, Weapon.VOID_SCYTHE, "damage-f"));
                    e.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, 300, 0));
                    disc(e.getLocation(), "void_ring", 2, 16);
                });
    }

    // ---------- Trinity Trident beam ----------

    void beam(LivingEntity caster, LivingEntity bossTarget) {
        List<ItemDisplay> pieces = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            ItemDisplay d = display(caster.getEyeLocation(), fx("beam"), 0f);
            d.setBillboard(Display.Billboard.FIXED);
            d.setBrightness(new Display.Brightness(15, 15));
            pieces.add(d);
        }
        every(160, t -> {
            if (caster.isDead() || (caster instanceof Player p && !p.isOnline())) return false;
            Location eye = caster.getEyeLocation();
            Vector dir = bossTarget == null ? eye.getDirection()
                    : bossTarget.getEyeLocation().toVector().subtract(eye.toVector()).normalize();
            RayTraceResult block = eye.getWorld().rayTraceBlocks(eye, dir, 25, FluidCollisionMode.NEVER, true);
            double length = block == null ? 25 : block.getHitPosition().distance(eye.toVector());
            for (int i = 0; i < pieces.size(); i++) {
                boolean show = i + 1.5 < length;
                Location piece = eye.clone().add(dir.clone().multiply(i + 1.5));
                piece.setDirection(dir);
                piece.subtract(0, 0.25, 0);
                pieces.get(i).teleport(piece);
                pose(pieces.get(i), new Quaternionf().rotationZ(t * 0.4f + i * 0.5f), show ? 1f : 0f, show ? 1f : 0f);
            }
            for (double d = 1; d < length; d += 0.5)
                {
                Location at = eye.clone().add(dir.clone().multiply(d));
                Fx.helix(at, dir, Color.AQUA, Color.BLUE, 0.3);
                particle(at, Particle.BUBBLE_POP, 1, 0.05);
                if (((int) (d * 2) + t) % 6 == 0) particle(at, Particle.ELECTRIC_SPARK, 2, 0.1);
            }
            if (t % 10 == 0) {
                RayTraceResult hit = eye.getWorld().rayTraceEntities(eye, dir, length, 0.3, e -> isEnemy(caster, e));
                if (hit != null && hit.getHitEntity() instanceof LivingEntity target)
                    hurt(caster, target, stats.damage(caster, Weapon.TRINITY_TRIDENT, "damage-f"));
                eye.getWorld().playSound(eye, Sound.ENTITY_GUARDIAN_ATTACK, 0.6f, 1.2f);
            }
            if (t % 5 == 0 && block != null && caster instanceof Player p) breakBlock(p, block.getHitBlock());
            return true;
        }, () -> pieces.forEach(this::discard));
    }

    private void breakBlock(Player p, Block b) {
        float hardness = b.getType().getHardness();
        if (!plugin.getConfig().getBoolean("beam-breaks-blocks") || hardness < 0 || hardness >= 50
                || b.getState() instanceof TileState) return; // spares bedrock, obsidian, chests
        BlockBreakEvent event = new BlockBreakEvent(b, p); // lets land-claim plugins veto
        Bukkit.getPluginManager().callEvent(event);
        if (!event.isCancelled()) b.breakNaturally();
    }

    // ---------- Dragon Destroyer ----------

    void breath(LivingEntity caster, Vector aim) {
        caster.getWorld().playSound(caster.getLocation(), Sound.ENTITY_ENDER_DRAGON_SHOOT, 1.5f, 1f);
        bolt(caster, aim, 1.1, 30, fx("breath_orb"),
                at -> {
                    Fx.streak(at, aim, Color.FUCHSIA, Color.PURPLE, 0.6);
                    particle(at, Particle.DRAGON_BREATH, 25, 0.35);
                },
                e -> {
                    hurt(caster, e, stats.damage(caster, Weapon.DRAGON_DESTROYER, "damage-shift"));
                    disc(e.getLocation(), "dragon_aura", 2.5, 20);
                    Fx.burst(e.getLocation().add(0, 1, 0), Color.FUCHSIA, Color.PURPLE, Particle.DRAGON_BREATH);
                });
    }

    void empower(Player p) {
        doubleDamage.put(p.getUniqueId(), System.currentTimeMillis() + 10000);
        p.sendActionBar(Component.text("1.5x DAMAGE for 10 seconds!", NamedTextColor.LIGHT_PURPLE));
        p.playSound(p, Sound.ENTITY_ENDER_DRAGON_GROWL, 1f, 1f);
        cling(p, "dragon_aura", 0.8f, 200, 0.15f);
        every(200, t -> {
            if (t % 4 == 0) Fx.helix(p.getLocation().add(0, 1, 0), new Vector(0, 1, 0), Color.FUCHSIA, Color.PURPLE, 0.8);
            return p.isOnline() && !p.isDead();
        }, null);
    }

    /** You sit on an invisible, weightless seat and the dragon model is drawn under you. */
    boolean ride(Player p) {
        if (mounts.containsKey(p.getUniqueId()) || p.isInsideVehicle()) return false;
        Location start = p.getLocation();
        if (start.clone().add(0, 2, 0).getBlock().isPassable()) start.add(0, 1.5, 0);
        Pig seat = p.getWorld().spawn(start, Pig.class, s -> {
            s.setInvisible(true);
            s.setSilent(true);
            s.setInvulnerable(true);
            s.setGravity(false);
            s.setAware(false);
            s.setCollidable(false);
            s.setPersistent(false);
            s.setAdult();
        });
        if (!seat.addPassenger(p)) {
            seat.remove();
            return false;
        }
        mounts.put(p.getUniqueId(), seat);
        temporary.add(seat);
        Rig dragon = Rig.dragon(plugin, seat.getLocation());
        int length = Math.max(1, plugin.getConfig().getInt("dragon-ride-seconds", 10)) * 20;
        p.sendActionBar(Component.text("W to fly where you look, SPACE to rise, SHIFT to get off",
                NamedTextColor.LIGHT_PURPLE));
        Vector glide = new Vector(); // the dragon speeds up and slows down gently
        every(length, t -> {
            if (!p.isOnline() || p.isDead() || seat.isDead() || !seat.getPassengers().contains(p)) return false;
            Input input = p.getCurrentInput();
            float yaw = p.getLocation().getYaw();
            Vector forward = p.getEyeLocation().getDirection();
            double rad = Math.toRadians(yaw);
            Vector right = new Vector(-Math.cos(rad), 0, -Math.sin(rad));
            Vector move = new Vector();
            if (input.isForward()) move.add(forward);
            if (input.isBackward()) move.subtract(forward);
            if (input.isRight()) move.add(right);
            if (input.isLeft()) move.subtract(right);
            if (input.isJump()) move.add(new Vector(0, 1, 0));
            if (move.lengthSquared() > 0.001) move.normalize().multiply(input.isSprint() ? 1.3 : 0.8);
            glide.multiply(0.8).add(move.multiply(0.2));
            seat.setVelocity(glide);
            seat.setRotation(yaw, 0);
            double flap = Math.sin(t * 0.35) * 0.55;
            dragon.update(seat.getLocation().add(0, -0.1, 0), yaw, new double[] {0, Math.sin(t * 0.18) * 0.06,
                    flap, -flap, 0});
            Location behind = seat.getLocation().subtract(forward.clone().setY(0).multiply(3));
            Fx.glow(behind, Color.FUCHSIA, Color.PURPLE, 4, 0.3);
            particle(behind, Particle.REVERSE_PORTAL, 4, 0.3);
            if (t % 12 == 0) p.getWorld().playSound(seat.getLocation(), Sound.ENTITY_ENDER_DRAGON_FLAP, 2f, 1f);
            return true;
        }, () -> {
            dragon.remove();
            endRide(p);
        });
        return true;
    }

    void endRide(Player p) {
        Pig seat = mounts.remove(p.getUniqueId());
        if (seat == null) return;
        seat.eject();
        discard(seat);
        p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 200, 0));
        noFall.put(p.getUniqueId(), System.currentTimeMillis() + 10000);
    }

    void shutdown() {
        Rig.removeAll();
        temporary.forEach(Entity::remove);
        temporary.clear();
        for (UUID id : aiDisabled)
            if (Bukkit.getEntity(id) instanceof Mob mob) mob.setAI(true);
    }
}
