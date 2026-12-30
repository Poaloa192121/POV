package me.legendary;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.*;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.*;

public class BossManager implements Listener {
    private static final double REAL_HEALTH = 1000; // the game caps health at 1024

    private enum Move { NONE, CAST, SLAM, SPIN, CHARGE, STORM, WAVE, NOVA }

    private static final class Boss {
        Weapon weapon;
        Husk body;
        Rig rig;
        BossBar bar;
        double maxHp;
        Move move = Move.NONE;
        int moveTicks, swingTicks, flinchTicks, age;
        double walk;
        Location last;
        Player target;
        org.bukkit.util.Vector dash;
        final List<Location> marks = new ArrayList<>();
        final Set<UUID> struck = new HashSet<>();
    }

    private final LegendaryPlugin plugin;
    private final Abilities abilities;
    private final Map<UUID, Boss> bosses = new HashMap<>();

    BossManager(LegendaryPlugin plugin, Abilities abilities) {
        this.plugin = plugin;
        this.abilities = abilities;
    }

    void spawn(Weapon w, Location at) {
        Boss b = new Boss();
        b.weapon = w;
        b.maxHp = Math.max(REAL_HEALTH, plugin.getConfig().getDouble("boss-hp", 10000));
        Husk husk = at.getWorld().spawn(at, Husk.class);
        b.body = husk;
        husk.leaveVehicle();
        husk.setInvisible(true);
        husk.setSilent(true);
        husk.setCanPickupItems(false);
        husk.getEquipment().clear();
        husk.setAdult();
        husk.setRemoveWhenFarAway(false);
        husk.setPersistent(false);
        husk.customName(Component.text(w.title + " Guardian", w.color));
        husk.setCustomNameVisible(true);
        husk.getAttribute(Attribute.SPAWN_REINFORCEMENTS).setBaseValue(0);
        husk.getAttribute(Attribute.MAX_HEALTH).setBaseValue(REAL_HEALTH);
        husk.setHealth(REAL_HEALTH);
        husk.getAttribute(Attribute.ATTACK_DAMAGE).setBaseValue(7);
        husk.getAttribute(Attribute.MOVEMENT_SPEED).setBaseValue(0.3);
        husk.getAttribute(Attribute.KNOCKBACK_RESISTANCE).setBaseValue(1);
        husk.getAttribute(Attribute.FOLLOW_RANGE).setBaseValue(48);
        husk.getAttribute(Attribute.SCALE).setBaseValue(plugin.getConfig().getDouble("boss-scale", 2.0));
        husk.setAI(false); // until the entrance animation is over
        b.rig = Rig.boss(plugin, w, at);
        b.bar = BossBar.bossBar(Component.text(w.title + " Guardian", w.color), 1f,
                BossBar.Color.PURPLE, BossBar.Overlay.NOTCHED_20);
        b.last = husk.getLocation();
        abilities.toughness.put(husk.getUniqueId(), REAL_HEALTH / b.maxHp);
        bosses.put(husk.getUniqueId(), b);
        at.getWorld().playSound(at, Sound.ENTITY_WITHER_SPAWN, 1.5f, 1.2f);

        abilities.every(Integer.MAX_VALUE, t -> {
            if (husk.isDead() || !husk.isValid() || !bosses.containsKey(husk.getUniqueId())) return false;
            tick(b);
            return true;
        }, () -> {
            if (!husk.isDead() && bosses.containsKey(husk.getUniqueId())) remove(b, true);
        });
    }

    private Color color(Boss b) { return Color.fromRGB(b.weapon.color.value()); }

    private boolean near(Boss b, Player p, double range) {
        return p.getWorld().equals(b.body.getWorld())
                && p.getLocation().distanceSquared(b.body.getLocation()) < range * range;
    }

    private void tick(Boss b) {
        Husk husk = b.body;
        int t = b.age++;
        double share = husk.getHealth() / REAL_HEALTH;
        boolean enraged = share < 0.35;
        b.bar.progress((float) Math.max(0, Math.min(1, share)));
        b.bar.name(Component.text(b.weapon.title + " Guardian  " + (int) Math.ceil(share * b.maxHp) + " HP"
                + (enraged ? "  ENRAGED" : ""), b.weapon.color));
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (near(b, p, 50)) p.showBossBar(b.bar);
            else p.hideBossBar(b.bar);
        }

        Location now = husk.getLocation();
        float yaw = husk.getBodyYaw();

        if (t <= 60) { // entrance: climbs out of the ground
            double rise = -4.5 * (1 - t / 60.0);
            double arms = t > 40 ? 2.6 : 0;
            b.rig.update(now.clone().add(0, rise, 0), yaw, new double[] {0, 0, arms, arms, 0, 0, 0});
            Abilities.particle(now.clone().add(0, 0.2, 0), Particle.LARGE_SMOKE, 6, 0.8);
            Fx.ring(now.clone().add(0, 0.2, 0), 1 + (t % 20) / 6.0, color(b), Color.BLACK);
            if (t == 60) {
                husk.setAI(true);
                Fx.shockwave(abilities, now, 7, color(b), Color.WHITE, Particle.END_ROD);
                husk.getWorld().playSound(now, Sound.ENTITY_ENDER_DRAGON_GROWL, 2f, 0.8f);
            }
            return;
        }

        if (t % (enraged ? 40 : 60) == 0 && b.move == Move.NONE) startMove(b);

        double moved = now.getWorld().equals(b.last.getWorld()) ? Math.min(0.4, now.distance(b.last)) : 0;
        b.last = now;
        b.walk += moved * 4;
        double swing = moved > 0.01 ? Math.sin(b.walk) * 0.8 : 0;
        double breathe = Math.sin(t * 0.1) * 0.1;
        double body = moved > 0.01 ? 0.08 : breathe * 0.25;
        double head = breathe * 0.5;
        // the sword arm stays held out; only the free arm swings while walking
        double right = 1.15 + swing * 0.15 + breathe, left = swing - breathe;
        double legRight = swing, legLeft = -swing;
        double weapon = breathe;
        float size = 1f, spin = 0f;
        double lift = Math.abs(swing) * 0.08;

        if (b.swingTicks > 0) { // melee chop
            double p = 1 - b.swingTicks-- / 10.0;
            left = 0.3;
            right = p < 0.4 ? 2.6 : 2.6 - (p - 0.4) * 5;
            weapon = p < 0.4 ? -0.6 : 1.4;
        }

        if (b.move != Move.NONE) {
            int m = b.moveTicks++;
            if (b.move == Move.CAST) {
                if (m < 20) { // wind up
                    right = left = 2.8 * m / 20.0;
                    head = -0.35 * m / 20.0;
                    lift += 0.4 * m / 20.0;
                    Abilities.particle(now.clone().add(0, 3.2, 0), Particle.END_ROD, 3, 0.6);
                } else {
                    if (m == 20) cast(b);
                    right = left = 1.4;
                    body = 0.3;
                    head = 0.25;
                    if (m >= 30) b.move = Move.NONE;
                }
            } else if (b.move == Move.SLAM) {
                if (m < 10) { // crouch
                    body = 0.45;
                    lift = -0.25;
                    right = left = -0.8;
                } else if (m == 10) {
                    husk.setVelocity(husk.getVelocity().setY(1.0));
                } else if (m < 24) {
                    right = left = 3.0;
                    legRight = legLeft = 0.6;
                    weapon = -1.2;
                    if (m == 18) husk.setVelocity(husk.getVelocity().setY(-1.2));
                } else {
                    right = left = 0.7;
                    body = 0.5;
                    if (m == 24) slam(b);
                    if (m >= 34) b.move = Move.NONE;
                }
            } else if (b.move == Move.CHARGE) {
                if (m < 15) { // sword drawn back, leaning in
                    right = -0.6; body = 0.3; weapon = -0.8;
                    if (b.target != null && b.target.getWorld().equals(now.getWorld())) {
                        org.bukkit.util.Vector to = b.target.getLocation().toVector().subtract(now.toVector()).setY(0);
                        if (to.lengthSquared() > 0.01) b.dash = to.normalize();
                    }
                    if (b.dash != null) for (int i = 2; i < 14; i += 2)
                        Fx.glow(now.clone().add(b.dash.clone().multiply(i)).add(0, 0.3, 0), color(b), Color.WHITE, 3, 0.2);
                } else {
                    right = 1.6; weapon = 0.8; body = 0.45;
                    legRight = Math.sin(m) * 1.0; legLeft = -legRight;
                    if (b.dash != null) husk.setVelocity(b.dash.clone().multiply(1.1).setY(husk.getVelocity().getY()));
                    for (LivingEntity e : abilities.enemies(husk, now, 4)) if (b.struck.add(e.getUniqueId())) {
                        strike(b, e, 14);
                        e.setVelocity(e.getVelocity().setY(0.7));
                    }
                    if (m % 3 == 0) Abilities.particle(now.clone().add(0, 1.5, 0), Particle.SWEEP_ATTACK, 3, 1);
                    if (m >= 30) b.move = Move.NONE;
                }
            } else if (b.move == Move.STORM) { // sword to the sky, then strikes under players
                right = left = m < 30 ? 2.9 : 0.8;
                weapon = m < 30 ? -0.9 : 1.2;
                head = -0.3;
                if (m < 30 && m % 4 == 0) for (Location mark : b.marks) {
                    Fx.ring(mark.clone().add(0, 0.2, 0), 3, color(b), Color.RED);
                    Fx.ring(mark.clone().add(0, 0.2, 0), 3 * (1 - m / 30.0), Color.WHITE, color(b));
                }
                if (m == 30) storm(b);
                if (m >= 45) b.move = Move.NONE;
            } else if (b.move == Move.WAVE) { // one big slash that throws a fan of projectiles
                if (m < 18) {
                    right = 2.7; weapon = -0.8; body = -0.2;
                    Fx.glow(now.clone().add(0, 4.5, 0), color(b), Color.WHITE, 6, 0.6);
                } else {
                    right = 0.5; weapon = 1.3; body = 0.4;
                    if (m == 18 || (enraged && m == 26)) wave(b);
                    if (m >= 34) b.move = Move.NONE;
                }
            } else if (b.move == Move.NOVA) { // jump over the ring
                if (m < 25) {
                    right = left = -0.5; body = 0.5; lift = -0.3;
                    if (m % 5 == 0) Fx.ring(now.clone().add(0, 0.3, 0), 6 - m / 5.0, color(b), Color.WHITE);
                } else {
                    right = left = 2.6; head = -0.4;
                    double r = 2 + (m - 25);
                    Fx.ring(now.clone().add(0, 0.3, 0), r, color(b), Color.WHITE);
                    for (LivingEntity e : abilities.enemies(husk, now, r + 1)) {
                        double flat = Math.hypot(e.getLocation().getX() - now.getX(), e.getLocation().getZ() - now.getZ());
                        if (flat > r - 1.2 && e.getLocation().getY() - now.getY() < 0.6 && b.struck.add(e.getUniqueId()))
                            strike(b, e, 14);
                    }
                    if (m >= 43) b.move = Move.NONE;
                }
            } else { // spin attack
                right = left = 1.57;
                weapon = 1.57;
                spin = m * 36f;
                if (m % 3 == 0) {
                    Fx.ring(now.clone().add(0, 1.4, 0), 3.5, color(b), Color.WHITE);
                    Abilities.particle(now.clone().add(0, 1.4, 0), Particle.SWEEP_ATTACK, 8, 2);
                }
                if (m % 10 == 5) {
                    husk.getWorld().playSound(now, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 2f, 0.6f);
                    for (LivingEntity e : abilities.enemies(husk, now, 4.5)) strike(b, e, 9);
                }
                if (m >= 30) b.move = Move.NONE;
            }
        }

        if (b.flinchTicks > 0) { // recoil when hit
            b.flinchTicks--;
            head -= 0.3;
            body -= 0.12;
            size = 0.95f;
        }
        if (enraged) {
            size *= 1.08f;
            head += Math.sin(t * 1.7) * 0.12;
            if (t % 4 == 0) {
                Abilities.particle(now.clone().add(0, 1.5, 0), Particle.FLAME, 4, 0.6);
                Fx.glow(now.clone().add(0, 2, 0), Color.RED, Color.BLACK, 6, 0.6);
            }
        }

        float headTurn = 0f;
        if (b.target != null && b.target.isOnline() && b.target.getWorld().equals(now.getWorld())) {
            double dx = b.target.getLocation().getX() - now.getX(), dz = b.target.getLocation().getZ() - now.getZ();
            float want = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float diff = ((want - yaw) % 360 + 540) % 360 - 180;
            headTurn = Math.max(-60f, Math.min(60f, diff));
        }
        b.rig.update(now.clone().add(0, lift, 0), yaw + spin,
                new double[] {body, head, right, left, legRight, legLeft, weapon}, size, headTurn);
        if (t % 3 == 0) Fx.helix(now.clone().add(0, 0.3 + (t % 60) / 25.0, 0), new org.bukkit.util.Vector(0, 1, 0),
                color(b), Color.BLACK, 1.1);
    }

    private List<Player> targets(Boss b) {
        List<Player> list = new ArrayList<>();
        for (Player p : b.body.getWorld().getPlayers())
            if (abilities.isEnemy(b.body, p) && near(b, p, 32) && b.body.hasLineOfSight(p)) list.add(p);
        Collections.shuffle(list);
        return list;
    }

    private void startMove(Boss b) {
        List<Player> list = targets(b);
        if (list.isEmpty()) return;
        b.target = list.get(0);
        b.body.setTarget(b.target);
        b.moveTicks = 0;
        double roll = Math.random();
        Move[] pick = {Move.CAST, Move.CAST, Move.SLAM, Move.SPIN, Move.CHARGE, Move.STORM, Move.WAVE, Move.NOVA};
        b.move = pick[(int) (roll * pick.length)];
        b.struck.clear();
        b.marks.clear();
        b.dash = null;
        if (b.move == Move.STORM)
            for (Player p : list.subList(0, Math.min(6, list.size()))) b.marks.add(p.getLocation().clone());
        // the glow and ring are the warning to get out of the way
        Fx.shockwave(abilities, b.body.getLocation(), 3, color(b), Color.WHITE, Particle.END_ROD);
        b.body.getWorld().playSound(b.body.getLocation(), Sound.ENTITY_EVOKER_PREPARE_ATTACK, 2f, 0.8f);
    }

    /** A boss hit: damage plus whatever its weapon's element does. */
    private void strike(Boss b, LivingEntity e, double amount) {
        Husk boss = b.body;
        abilities.hurt(boss, e, amount * plugin.getConfig().getDouble("boss-damage", 1.0));
        switch (b.weapon) {
            case LIFE_STAFF -> boss.setHealth(Math.min(REAL_HEALTH, boss.getHealth() + REAL_HEALTH * 0.004));
            case BLAZEBRINGER -> e.setFireTicks(100);
            case FROSTBITE -> abilities.freeze(e, 30);
            case WIND_WHIP -> e.setVelocity(e.getVelocity().setY(1.1));
            case EARTH_BLADE -> {
                e.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 60, 2));
                e.addPotionEffect(new PotionEffect(PotionEffectType.POISON, 80, 1));
            }
            case VOID_SCYTHE -> e.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, 100, 1));
            case TRINITY_TRIDENT -> {
                org.bukkit.util.Vector pull = boss.getLocation().toVector().subtract(e.getLocation().toVector());
                if (pull.lengthSquared() > 1) e.setVelocity(pull.normalize().multiply(0.9).setY(0.35));
            }
            case DRAGON_DESTROYER -> e.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, 100, 0));
            case HEROIC_HAMMER -> e.setVelocity(e.getVelocity().setY(0.9));
        }
    }

    private String element(Weapon w, boolean ground) {
        return switch (w) {
            case LIFE_STAFF -> ground ? "heal_circle" : "breath_orb";
            case BLAZEBRINGER -> ground ? "flame_pillar" : "fire_orb";
            case FROSTBITE -> ground ? "ice_cluster" : "ice_spike";
            case WIND_WHIP -> ground ? "wind_ring" : "water_orb";
            case EARTH_BLADE -> ground ? "vine_circle" : "breath_orb";
            case VOID_SCYTHE -> ground ? "void_ring" : "void_orb";
            case TRINITY_TRIDENT -> ground ? "shock_ring" : "water_orb";
            case DRAGON_DESTROYER -> ground ? "dragon_aura" : "breath_orb";
            case HEROIC_HAMMER -> ground ? "shock_ring" : "fire_orb";
        };
    }

    private void storm(Boss b) {
        for (Location mark : b.marks) {
            if (b.weapon == Weapon.BLAZEBRINGER || b.weapon == Weapon.FROSTBITE)
                abilities.sprout(mark, element(b.weapon, true), 3f, 24);
            else abilities.disc(mark, element(b.weapon, true), 3, 24);
            Fx.burst(mark.clone().add(0, 1, 0), color(b), Color.WHITE, Particle.END_ROD);
            Abilities.particle(mark, Particle.EXPLOSION, 3, 1);
            mark.getWorld().playSound(mark, Sound.ENTITY_LIGHTNING_BOLT_IMPACT, 1.5f, 0.8f);
            for (LivingEntity e : abilities.enemies(b.body, mark, 3)) strike(b, e, 14);
        }
    }

    private void wave(Boss b) {
        if (b.target == null || !b.target.getWorld().equals(b.body.getWorld())) return;
        org.bukkit.util.Vector front = aim(b.body, b.target);
        b.body.getWorld().playSound(b.body.getLocation(), Sound.ENTITY_PLAYER_ATTACK_SWEEP, 2f, 0.5f);
        for (int i = -4; i <= 4; i++)
            abilities.bolt(b.body, front.clone().rotateAroundY(i * 0.2), 1.1, 30, Abilities.fx(element(b.weapon, false)),
                    at -> Fx.glow(at, color(b), Color.WHITE, 6, 0.2), e -> strike(b, e, 10));
    }

    private void slam(Boss b) {
        Location at = b.body.getLocation();
        Fx.shockwave(abilities, at, 8, color(b), Color.BLACK, Particle.CLOUD);
        abilities.disc(at, "shock_ring", 8, 18);
        Abilities.particle(at, Particle.EXPLOSION, 6, 2);
        at.getWorld().playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 2f, 0.7f);
        for (LivingEntity e : abilities.enemies(b.body, at, 8)) {
            strike(b, e, 12);
            e.setVelocity(e.getVelocity().setY(0.8));
        }
    }

    /** The boss's weapon power, aimed at up to five players at once. */
    private void cast(Boss b) {
        Husk boss = b.body;
        List<Player> list = targets(b);
        if (list.isEmpty()) return;
        List<Player> some = list.subList(0, Math.min(5, list.size()));
        switch (b.weapon) {
            case LIFE_STAFF -> {
                boss.setHealth(Math.min(REAL_HEALTH, boss.getHealth() + REAL_HEALTH * 0.03));
                Abilities.particle(boss.getLocation().add(0, 2.5, 0), Particle.HEART, 20, 0.8);
                for (Player p : some) abilities.bolt(boss, aim(boss, p), 1.0, 30, null,
                        at -> Fx.glow(at, Color.LIME, Color.YELLOW, 8, 0.2), e -> abilities.hurt(boss, e, 6));
            }
            case BLAZEBRINGER -> {
                abilities.inferno(boss);
                for (Player p : some) abilities.fireball(boss, aim(boss, p));
            }
            case FROSTBITE -> {
                for (Player p : some) abilities.bolt(boss, aim(boss, p), 1.3, 35, Abilities.fx("ice_spike"),
                        at -> Abilities.particle(at, Particle.SNOWFLAKE, 10, 0.2), e -> {
                            abilities.hurt(boss, e, 5);
                            abilities.freeze(e, 40);
                            abilities.cling(e, "ice_cluster", 1.0f, 40, 0f);
                        });
            }
            case WIND_WHIP -> abilities.gale(boss);
            case EARTH_BLADE -> abilities.vines(boss);
            case VOID_SCYTHE -> {
                for (Player p : some) abilities.voidBurst(boss, aim(boss, p));
                abilities.scytheThrow(boss, aim(boss, some.get(0)));
            }
            case TRINITY_TRIDENT -> {
                abilities.beam(boss, some.get(0));
                for (Player p : some) abilities.bolt(boss, aim(boss, p), 1.2, 30, null,
                        at -> Abilities.particle(at, Particle.SPLASH, 15, 0.2), e -> abilities.hurt(boss, e, 5));
            }
            case DRAGON_DESTROYER -> {
                for (Player p : some) abilities.breath(boss, aim(boss, p));
            }
            case HEROIC_HAMMER -> abilities.paladin(boss,
                    abilities.stats.damage(boss, Weapon.HEROIC_HAMMER, "damage-shift"));
        }
    }

    private org.bukkit.util.Vector aim(Husk boss, Player p) {
        return p.getEyeLocation().toVector().subtract(boss.getEyeLocation().toVector()).normalize();
    }

    private void remove(Boss b, boolean removeRig) {
        bosses.remove(b.body.getUniqueId());
        abilities.toughness.remove(b.body.getUniqueId());
        abilities.clearCharges(b.body.getUniqueId());
        Bukkit.getOnlinePlayers().forEach(p -> p.hideBossBar(b.bar));
        if (removeRig) b.rig.remove();
    }

    /** Spins, floats up, shrinks and bursts. */
    private void deathAnimation(Boss b, Location at, float yaw) {
        at.getWorld().playSound(at, Sound.ENTITY_WITHER_DEATH, 1.5f, 1.3f);
        abilities.every(60, t -> {
            double p = t / 60.0;
            double arms = 3.0 * Math.min(1, p * 2);
            b.rig.update(at.clone().add(0, p * 2.5, 0), yaw + (float) (p * p * 1440),
                    new double[] {-0.3, -0.6, arms, arms, 0.3, -0.3, 0}, (float) (1 - p * 0.8), 0f);
            Fx.glow(at.clone().add(0, 1 + p * 2.5, 0), color(b), Color.WHITE, 10, 0.7);
            if (t % 12 == 0) Fx.shockwave(abilities, at, 3 + p * 5, color(b), Color.WHITE, Particle.END_ROD);
            return true;
        }, () -> {
            b.rig.remove();
            Location top = at.clone().add(0, 3, 0);
            Abilities.particle(top, Particle.EXPLOSION_EMITTER, 1, 0);
            Fx.burst(top, color(b), Color.WHITE, Particle.FIREWORK);
            at.getWorld().playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 2f, 1f);
        });
    }

    @EventHandler
    public void onDeath(EntityDeathEvent event) {
        Boss b = bosses.get(event.getEntity().getUniqueId());
        if (b == null) return;
        event.setDroppedExp(1000);
        event.getDrops().clear();
        Location at = b.body.getLocation();
        if (plugin.getConfig().getBoolean("boss-drop-weapon", true)) {
            Item drop = at.getWorld().dropItem(at.clone().add(0, 1, 0), b.weapon.item(plugin));
            drop.setUnlimitedLifetime(true);
            drop.setInvulnerable(true);
            drop.setGlowing(true);
        }
        b.body.setInvisible(true);
        remove(b, false);
        deathAnimation(b, at, b.body.getBodyYaw());
    }

    /** Shrinks incoming damage, which gives the boss its large health pool. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHit(EntityDamageEvent event) {
        Boss b = bosses.get(event.getEntity().getUniqueId());
        if (b == null) return;
        var cause = event.getCause();
        if (cause == EntityDamageEvent.DamageCause.KILL || cause == EntityDamageEvent.DamageCause.VOID) return;
        if (cause == EntityDamageEvent.DamageCause.FALL || cause == EntityDamageEvent.DamageCause.SUFFOCATION
                || b.age <= 60) {
            event.setCancelled(true);
            return;
        }
        event.setDamage(event.getDamage() * REAL_HEALTH / b.maxHp);
        b.flinchTicks = 4;
        Abilities.particle(b.body.getLocation().add(0, 1.4, 0), Particle.DAMAGE_INDICATOR, 4, 0.3);
    }

    @EventHandler(ignoreCancelled = true)
    public void onSwing(EntityDamageByEntityEvent event) {
        Boss b = bosses.get(event.getDamager().getUniqueId());
        if (b != null && event.getCause() == EntityDamageEvent.DamageCause.ENTITY_ATTACK) b.swingTicks = 10;
    }

    /** Stops bosses burning. */
    @EventHandler
    public void onCombust(EntityCombustEvent event) {
        if (bosses.containsKey(event.getEntity().getUniqueId())) event.setCancelled(true);
    }

    /** Keeps the invisible husk from turning into a zombie in water. */
    @EventHandler
    public void onTransform(EntityTransformEvent event) {
        if (bosses.containsKey(event.getEntity().getUniqueId())) event.setCancelled(true);
    }

    void shutdown() {
        for (Boss b : new ArrayList<>(bosses.values())) {
            remove(b, true);
            b.body.remove();
        }
    }
}
