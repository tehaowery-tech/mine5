package dev.mbcombat;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class MbCombat extends JavaPlugin {
    /** Межі власної чутливості, яку гравець може задати командою. */
    private static final double MIN_SENSITIVITY = 0.01;
    private static final double MAX_SENSITIVITY = 0.30;

    private Settings settings;
    private Hud hud;
    private PlayerData data;
    private final Map<UUID, AimState> states = new HashMap<>();
    private long tick;
    private NamespacedKey weaponKey;
    private NamespacedKey specKey;
    private final Map<String, WeaponType> specCache = new HashMap<>();
    private final Map<UUID, WeaponSpec> drafts = new HashMap<>();
    private static final UUID DAMAGE_UUID = UUID.fromString("6d0b4f10-3c5e-4f0a-9d53-0a6b1f8e1001");
    private static final UUID WEIGHT_UUID = UUID.fromString("6d0b4f10-3c5e-4f0a-9d53-0a6b1f8e1003");
    private static final UUID HORSE_UUID = UUID.fromString("6d0b4f10-3c5e-4f0a-9d53-0a6b1f8e1004");
    private final Map<UUID, HorseState> horses = new HashMap<>();
    private static final UUID SPEED_UUID = UUID.fromString("6d0b4f10-3c5e-4f0a-9d53-0a6b1f8e1002");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        weaponKey = new NamespacedKey(this, "weapon");
        specKey = new NamespacedKey(this, "spec");
        settings = new Settings(getConfig());
        hud = new Hud(this);
        data = new PlayerData(this);

        Bukkit.getPluginManager().registerEvents(new CombatListener(this), this);
        Bukkit.getPluginManager().registerEvents(new WeaponMenu(this), this);
        Bukkit.getScheduler().runTaskTimer(this, this::tickAll, 1L, 1L);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            AimState st = states.get(p.getUniqueId());
            if (st != null && st.hudShown) hud.hide(p);
            clearWeight(p);
        }
        for (UUID id : new ArrayList<>(horses.keySet())) releaseHorse(id);
        states.clear();
        if (data != null) data.save();
    }

    public Settings settings() {
        return settings;
    }

    public long currentTick() {
        return tick;
    }

    public AimState state(Player p) {
        return states.computeIfAbsent(p.getUniqueId(), k -> {
            AimState st = new AimState();
            st.sensitivityOverride = data.sensitivity(k);
            return st;
        });
    }

    /** Тип зброї, виданий предмету командою /mbcombat weapon (або null). */
    public WeaponType weaponOf(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        var pdc = item.getItemMeta().getPersistentDataContainer();
        String spec = pdc.get(specKey, PersistentDataType.STRING);
        if (spec != null) {
            if (specCache.size() > 512) specCache.clear();
            return specCache.computeIfAbsent(spec, k -> WeaponSpec.parse(k).toType());
        }
        String id = pdc.get(weaponKey, PersistentDataType.STRING);
        return id == null ? null : settings.weapons.get(id);
    }

    public WeaponSpec draft(Player p) {
        return drafts.computeIfAbsent(p.getUniqueId(), k -> new WeaponSpec());
    }

    public void setDraft(Player p, WeaponSpec spec) {
        drafts.put(p.getUniqueId(), spec);
    }

    /** Власна зброя з предмета (або null, якщо це не предмет, створений меню). */
    public WeaponSpec specOf(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        String text = item.getItemMeta().getPersistentDataContainer().get(specKey, PersistentDataType.STRING);
        if (text == null) return null;
        WeaponSpec spec = WeaponSpec.parse(text);
        ItemMeta meta = item.getItemMeta();
        if (meta.hasDisplayName()) {
            spec.name = LegacyComponentSerializer.legacyAmpersand().serialize(meta.displayName());
        }
        return spec;
    }

    /** Робить із предмета власну зброю: модель, назва, шкода, швидкість, опис. Предмет стає базовим матеріалом. */
    public ItemStack applySpec(ItemStack item, WeaponSpec sp) {
        item.setType(settings.weaponBaseMaterial);
        ItemMeta meta = item.getItemMeta();
        meta.getPersistentDataContainer().remove(weaponKey);
        meta.getPersistentDataContainer().set(specKey, PersistentDataType.STRING, sp.serialize());
        meta.setCustomModelData(WeaponSpec.MODEL_BASE + Math.max(1, Math.min(WeaponSpec.TEXTURES, sp.model)));
        meta.displayName(LegacyComponentSerializer.legacyAmpersand().deserialize(sp.name)
                .decoration(TextDecoration.ITALIC, false));
        meta.removeAttributeModifier(org.bukkit.attribute.Attribute.GENERIC_ATTACK_DAMAGE);
        meta.removeAttributeModifier(org.bukkit.attribute.Attribute.GENERIC_ATTACK_SPEED);
        meta.addAttributeModifier(org.bukkit.attribute.Attribute.GENERIC_ATTACK_DAMAGE, new AttributeModifier(
                DAMAGE_UUID, "mbcombat.damage", sp.damage - 1.0, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlot.HAND));
        meta.addAttributeModifier(org.bukkit.attribute.Attribute.GENERIC_ATTACK_SPEED, new AttributeModifier(
                SPEED_UUID, "mbcombat.speed", sp.speed - 4.0, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlot.HAND));
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);

        List<String> lore = new ArrayList<>();
        lore.add("§7Тип атаки: §f" + (sp.sweep ? "рубаюча (дуга)" : "колюча (випад)"));
        lore.add("§7Шкода: §f" + fmt(sp.damage) + "  §7Швидкість: §f" + fmt(sp.speed));
        lore.add("§7Дальність: §f" + fmt(sp.reach) + (sp.pierce > 0 ? "  §7Пробиття броні: §f" + Math.round(sp.pierce * 100) + "%" : ""));
        if (sp.weight > 0) lore.add("§7Вага: §f" + fmt(sp.weight));
        if (Math.abs(sp.shieldDamage - 1.0) > 0.001) lore.add("§7Шкода щиту: §fx" + fmt(sp.shieldDamage));
        if (sp.twoHanded) lore.add("§7Двуручна");
        if (sp.brace) lore.add("§7Удар розбігу (ПКМ): §fx" + fmt(sp.braceDamage) + ", перезарядка " + fmt(sp.braceCooldown / 20.0) + " с");
        if (sp.throwable) lore.add("§7Метальна (ПКМ): §f" + fmt(sp.throwDamage) + " шкоди, перезарядка " + fmt(sp.throwCooldown / 20.0) + " с");
        meta.setLore(lore);
        item.setItemMeta(meta);
        return item;
    }

    /** Зброя: або предмет із виданим типом, або матеріал із weapon-suffixes. */
    public boolean isWeapon(ItemStack item) {
        if (item == null) return false;
        return weaponOf(item) != null || settings.isWeapon(item.getType());
    }

    public boolean isActive(Player p) {
        return !data.isDisabled(p.getUniqueId());
    }

    public void forget(Player p) {
        if (p.getVehicle() instanceof AbstractHorse h) releaseHorse(h.getUniqueId());
        clearWeight(p);
        states.remove(p.getUniqueId());
    }

    /** Вага зброї в руці сповільнює рух (тимчасовий модифікатор, не зберігається у файлі гравця). */
    private void applyWeight(Player p, AimState st, double penalty) {
        if (Math.abs(st.weightPenalty - penalty) < 1.0e-6) return;
        AttributeInstance inst = p.getAttribute(Attribute.GENERIC_MOVEMENT_SPEED);
        if (inst == null) return;
        for (AttributeModifier m : new ArrayList<>(inst.getModifiers())) {
            if (m.getUniqueId().equals(WEIGHT_UUID)) inst.removeModifier(m);
        }
        if (penalty > 0.0) {
            inst.addTransientModifier(new AttributeModifier(WEIGHT_UUID, "mbcombat.weight", -penalty,
                    AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
        st.weightPenalty = penalty;
    }

    private void clearWeight(Player p) {
        AttributeInstance inst = p.getAttribute(Attribute.GENERIC_MOVEMENT_SPEED);
        if (inst == null) return;
        for (AttributeModifier m : new ArrayList<>(inst.getModifiers())) {
            if (m.getUniqueId().equals(WEIGHT_UUID)) inst.removeModifier(m);
        }
    }

    /** Стан коня під вершником: як довго він безперервно рухається і чи котиться за інерцією. */
    private static final class HorseState {
        boolean init;
        double lx;
        double lz;
        double lastD;
        double lastDx;
        double lastDz;
        int moving;
        boolean coasting;
        double coastSpeed;
        double cdx;
        double cdz;
        final Map<UUID, Long> trampled = new HashMap<>();
    }

    /**
     * Ходи коня: швидкість росте ступенями (крок, рись, галоп) за час безперервного руху, а після
     * відпускання клавіші кінь ще трохи котиться за інерцією. Керування те саме (WASD), змінюється лише розгін.
     */
    private void tickHorse(Player p, AbstractHorse h) {
        HorseState hs = horses.computeIfAbsent(h.getUniqueId(), k -> new HorseState());
        Location loc = h.getLocation();
        if (!hs.init) {
            hs.init = true;
            hs.lx = loc.getX();
            hs.lz = loc.getZ();
            return;
        }
        double dx = loc.getX() - hs.lx;
        double dz = loc.getZ() - hs.lz;
        double d = Math.hypot(dx, dz);
        if (d > 3.0) { // телепорт
            d = 0.0;
            dx = 0.0;
            dz = 0.0;
        }

        if (settings.horseGaitEnabled) {
            if (d > 0.04) hs.moving = Math.min(settings.horseAccelTicks, hs.moving + 1);
            else hs.moving = Math.max(0, hs.moving - 3);
            double frac = settings.horseStartFraction
                    + (1.0 - settings.horseStartFraction) * hs.moving / (double) settings.horseAccelTicks;
            setHorseSpeedModifier(h, -(1.0 - frac));
        } else {
            setHorseSpeedModifier(h, 0.0);
        }

        if (settings.horseInertia) {
            if (!hs.coasting) {
                if (hs.lastD > 0.12 && d < hs.lastD * 0.75) {
                    double len = Math.hypot(hs.lastDx, hs.lastDz);
                    if (len > 1.0e-6) {
                        hs.coasting = true;
                        hs.coastSpeed = hs.lastD * settings.horseCoast;
                        hs.cdx = hs.lastDx / len;
                        hs.cdz = hs.lastDz / len;
                    }
                }
            } else if (d > hs.coastSpeed * 1.25 + 0.02 || d < hs.coastSpeed * 0.3) {
                hs.coasting = false;       // гравець знову дав газ або кінь упирається в перешкоду
            } else {
                hs.coastSpeed *= settings.horseCoast;
            }
            if (hs.coasting && hs.coastSpeed > 0.04) {
                Vector v = h.getVelocity();
                h.setVelocity(new Vector(hs.cdx * hs.coastSpeed, v.getY(), hs.cdz * hs.coastSpeed));
            } else {
                hs.coasting = false;
            }
        }

        if (settings.trampleEnabled && d >= settings.trampleMinSpeed) trample(p, h, hs, d, dx, dz);

        hs.lastD = d;
        if (d > 1.0e-4) {
            hs.lastDx = dx;
            hs.lastDz = dz;
        }
        hs.lx = loc.getX();
        hs.lz = loc.getZ();
    }

    /** Кінь на галопі топче тих, на кого наскочив: шкода росте зі швидкістю, у кожної цілі своя перезарядка. */
    private void trample(Player rider, AbstractHorse h, HorseState hs, double d, double dx, double dz) {
        double len = Math.hypot(dx, dz);
        if (len < 1.0e-6) return;
        double nx = dx / len;
        double nz = dz / len;
        for (Entity e : h.getNearbyEntities(1.0, 0.8, 1.0)) {
            if (!(e instanceof LivingEntity le) || e instanceof org.bukkit.entity.ArmorStand || le.isDead()) continue;
            if (e.equals(rider) || e.equals(h) || e instanceof AbstractHorse) continue;
            if (h.getPassengers().contains(e) || h.equals(e.getVehicle())) continue;
            if (e instanceof org.bukkit.entity.Tameable t && rider.equals(t.getOwner())) continue;
            if (e instanceof Player pl) {
                if (!settings.trampleAffectsPlayers) continue;
                if (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR) continue;
            } else if (!settings.trampleAffectsMobs) {
                continue;
            }
            Vector to = e.getLocation().toVector().subtract(h.getLocation().toVector());
            if (to.getX() * nx + to.getZ() * nz < -0.2) continue;   // тільки те, що попереду або збоку
            Long last = hs.trampled.get(e.getUniqueId());
            if (last != null && tick - last < settings.trampleCooldown) continue;
            hs.trampled.put(e.getUniqueId(), tick);

            le.damage(settings.trampleBase + d * settings.tramplePerSpeed, h);
            le.setVelocity(le.getVelocity().add(new Vector(nx * settings.trampleKnockback, 0.25, nz * settings.trampleKnockback)));
            if (settings.trampleSound) {
                h.getWorld().playSound(e.getLocation(), Sound.ENTITY_HORSE_STEP_WOOD, SoundCategory.NEUTRAL, 1.0f, 0.6f);
                h.getWorld().playSound(e.getLocation(), Sound.ENTITY_PLAYER_ATTACK_KNOCKBACK, SoundCategory.PLAYERS, 0.8f, 0.8f);
            }
            h.getWorld().spawnParticle(Particle.CLOUD, e.getLocation().add(0, 0.2, 0), 6, 0.3, 0.1, 0.3, 0.05);
        }
        hs.trampled.values().removeIf(t -> tick - t > 200);
    }

    private void setHorseSpeedModifier(AbstractHorse h, double amount) {
        AttributeInstance inst = h.getAttribute(Attribute.GENERIC_MOVEMENT_SPEED);
        if (inst == null) return;
        AttributeModifier current = null;
        for (AttributeModifier m : inst.getModifiers()) {
            if (m.getUniqueId().equals(HORSE_UUID)) current = m;
        }
        if (current != null && Math.abs(current.getAmount() - amount) < 0.01) return;
        if (current != null) inst.removeModifier(current);
        if (amount < -0.001) {
            inst.addTransientModifier(new AttributeModifier(HORSE_UUID, "mbcombat.gait", amount,
                    AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
    }

    /** Збиває вершника з коня і на кілька секунд забороняє сісти назад. */
    public void unseat(Player rider) {
        if (!(rider.getVehicle() instanceof AbstractHorse)) return;
        rider.leaveVehicle();
        state(rider).remountBlockedUntil = tick + settings.horseRemountTicks;
        rider.setVelocity(rider.getVelocity().add(new Vector(0, 0.35, 0)));
        rider.getWorld().playSound(rider.getLocation(), Sound.ENTITY_PLAYER_ATTACK_KNOCKBACK, SoundCategory.PLAYERS, 1.0f, 0.7f);
        rider.sendActionBar(Component.text("Вас збито з коня!", NamedTextColor.RED));
    }

    public boolean mountBlocked(Player p) {
        return tick < state(p).remountBlockedUntil;
    }

    private void releaseHorse(UUID id) {
        horses.remove(id);
        Entity e = Bukkit.getEntity(id);
        if (e instanceof AbstractHorse h) setHorseSpeedModifier(h, 0.0);
    }

    private void tickAll() {
        tick++;
        java.util.Set<UUID> riddenNow = new java.util.HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            AimState st = state(p);

            if (p.isDead() || p.getGameMode() == GameMode.SPECTATOR) {
                st.drawTicks = 0;
                hideHud(p, st);
                continue;
            }

            // приціл відстежуємо завжди, щоб напрямок був актуальний у момент удару
            st.update(p, settings);
            st.trackMotion(p);
            st.cdSample = p.getAttackCooldown();
            if (settings.horseEnabled && isActive(p) && p.getVehicle() instanceof AbstractHorse horse
                    && p.equals(horse.getPassengers().isEmpty() ? null : horse.getPassengers().get(0))) {
                riddenNow.add(horse.getUniqueId());
                tickHorse(p, horse);
            }
            {
                WeaponType wt = isActive(p) ? weaponOf(p.getInventory().getItemInMainHand()) : null;
                double penalty = wt == null ? 0.0
                        : Math.min(settings.weightMaxPenalty, wt.weight * settings.weightPenaltyPerPoint);
                applyWeight(p, st, penalty);
            }

            PlayerInventory inv = p.getInventory();
            Material main = inv.getItemInMainHand().getType();
            Material off = inv.getItemInOffHand().getType();

            // лук: показуємо приціл, поки тятива натягнута
            boolean bowInHand = main == Material.BOW || (off == Material.BOW && main == Material.AIR);
            boolean drawing = settings.archEnabled && isActive(p)
                    && bowInHand && p.isHandRaised() && !p.isBlocking();
            if (drawing) {
                st.drawTicks++;
                if (settings.archCrosshair && settings.useFont) {
                    double force = Archery.force(st.drawTicks, settings.archFullTicks);
                    int level = Archery.level(settings,
                            Archery.spread(settings, force, st.moveFactor(p), st.drawTicks));
                    if (!st.hudShown || st.shownLevel != level || tick - st.lastHudTick >= settings.refreshTicks) {
                        hud.showCrosshair(p, level);
                        st.hudShown = true;
                        st.shownLevel = level;
                        st.shownSword = null;
                        st.shownShield = null;
                        st.lastHudTick = tick;
                    }
                    continue;
                }
            } else {
                st.drawTicks = 0;
            }

            WeaponType heldType = weaponOf(inv.getItemInMainHand());
            if (heldType != null && heldType.brace && isActive(p)) tickBrace(p, st, heldType);
            if (!isActive(p) || !isWeapon(inv.getItemInMainHand())) {
                hideHud(p, st);
                continue;
            }

            // виставлений спис: приціл як остання стадія прицілу лука; під час перезарядки він
            // розширюється і звужується назад, коли удар знову готовий
            if (heldType != null && heldType.brace && settings.braceIndicator
                    && tick - st.braceUseTick <= settings.braceHoldTicks) {
                int level = 0;
                if (tick < st.braceReadyTick && heldType.braceCooldown > 0) {
                    double left = (st.braceReadyTick - tick) / (double) heldType.braceCooldown;
                    level = (int) Math.round(Math.min(1.0, left) * (Settings.CROSSHAIR_LEVELS - 1));
                }
                if (settings.useFont) {
                    if (!st.hudShown || st.shownLevel != level || tick - st.lastHudTick >= settings.refreshTicks) {
                        hud.showCrosshair(p, level);
                        st.hudShown = true;
                        st.shownLevel = level;
                        st.shownSword = null;
                        st.shownShield = null;
                        st.lastHudTick = tick;
                    }
                } else if (tick - st.lastHudTick >= settings.refreshTicks) {
                    p.sendActionBar(Component.text(level == 0 ? "Спис виставлено" : "Спис перезаряджається",
                            level == 0 ? NamedTextColor.GREEN : NamedTextColor.GRAY));
                    st.lastHudTick = tick;
                }
                continue;
            }

            // під час перезарядки щита його стрілка ховається
            boolean hasShield = off == Material.SHIELD && !(heldType != null && heldType.twoHanded)
                    && tick >= st.shieldReadyTick
                    && tick >= st.shieldBrokenUntil;
            Direction sword = st.direction();
            Direction shield = hasShield ? sword.opposite() : null;

            if (tick - st.enemyCheckTick >= 2) {
                st.enemyCheckTick = tick;
                st.lastEnemy = settings.useFont ? enemyDirection(p) : null;
            }
            Direction enemy = st.lastEnemy;

            boolean changed = !st.hudShown || st.shownSword != sword || st.shownShield != shield
                    || st.shownEnemy != enemy;
            if (changed || tick - st.lastHudTick >= settings.refreshTicks) {
                hud.show(p, sword, shield, enemy);
                st.hudShown = true;
                st.shownSword = sword;
                st.shownShield = shield;
                st.shownEnemy = enemy;
                st.shownLevel = -1;
                st.lastHudTick = tick;
            }
        }

        // коні без вершника: прибираємо модифікатор ходу
        if (!horses.isEmpty()) {
            for (UUID id : new ArrayList<>(horses.keySet())) {
                if (!riddenNow.contains(id)) releaseHorse(id);
            }
        }
    }

    /**
     * Удар розбігу: зброя виставлена (ПКМ утримується), гравець (або кінь під ним) біжить на ворога,
     * на відстані до braceRange блоків ворога протикає. Шкода росте зі швидкістю, потім перезарядка.
     */
    private void tickBrace(Player p, AimState st, WeaponType w) {
        if (tick - st.braceUseTick > settings.braceHoldTicks) return;   // ПКМ не утримується
        if (tick < st.braceReadyTick) return;
        if (settings.twoHandedRequireFree && w.twoHanded && !p.getInventory().getItemInOffHand().getType().isAir()) return;

        double speed = st.speed();
        if (speed < settings.braceMinSpeed) return;
        double[] mv = st.moveDir();

        boolean mounted = p.getVehicle() instanceof AbstractHorse;
        double range = settings.braceRange + (mounted ? settings.braceMountedRangeBonus : 0.0);

        Location eye = p.getEyeLocation();
        Vector look = eye.getDirection();
        // рухаємось у бік погляду, а не боком чи назад
        double lh = Math.hypot(look.getX(), look.getZ());
        if (lh < 1.0e-6) return;
        double align = (mv[0] * look.getX() + mv[1] * look.getZ()) / lh;
        if (align < 0.6) return;

        RayTraceResult blk = p.getWorld().rayTraceBlocks(eye, look, range, FluidCollisionMode.NEVER, true);
        double max = blk != null && blk.getHitPosition() != null
                ? Math.min(range, blk.getHitPosition().distance(eye.toVector())) : range;
        RayTraceResult hit = p.getWorld().rayTraceEntities(eye, look, max, 0.3, e ->
                e != p && !e.equals(p.getVehicle()) && e instanceof LivingEntity le && !le.isDead()
                        && !le.isInvulnerable() && !p.getPassengers().contains(e)
                        && !(e instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR));
        if (hit == null || !(hit.getHitEntity() instanceof LivingEntity target)) return;

        double base = p.getAttribute(Attribute.GENERIC_ATTACK_DAMAGE) == null ? 1.0
                : p.getAttribute(Attribute.GENERIC_ATTACK_DAMAGE).getValue();
        double speedMult = Math.min(settings.braceMaxMultiplier, 1.0 + speed * settings.braceSpeedScale);
        double damage = base * w.damage * w.braceDamage * speedMult
                * (mounted ? settings.braceMountedMultiplier : 1.0);

        if (target instanceof AbstractHorse) damage *= settings.horseChargeVsHorse;

        st.braceReadyTick = tick + w.braceCooldown;
        st.chargeHit = true;
        try {
            target.damage(damage, p);
        } finally {
            st.chargeHit = false;
        }

        // удар по коню або вершнику може збити вершника з сідла
        if (settings.horseKnockdown) {
            Entity rider = target instanceof AbstractHorse hh && !hh.getPassengers().isEmpty()
                    ? hh.getPassengers().get(0) : (target.getVehicle() instanceof AbstractHorse ? target : null);
            if (rider instanceof Player rp && ThreadLocalRandom.current().nextDouble() < settings.horseChargeUnseat) {
                unseat(rp);
            }
        }

        // додатковий поштовх уздовж руху
        Vector push = new Vector(mv[0], 0, mv[1]).multiply(settings.braceKnockback * Math.min(2.0, 0.5 + speed * 3.0)).setY(0.15);
        target.setVelocity(target.getVelocity().add(push));

        Location at = target.getLocation().add(0, target.getHeight() * 0.6, 0);
        p.getWorld().spawnParticle(Particle.CRIT, at, 18, 0.2, 0.2, 0.2, 0.4);
        p.getWorld().playSound(at, Sound.ITEM_TRIDENT_HIT, SoundCategory.PLAYERS, settings.soundVolume, 0.7f);
        p.getWorld().playSound(at, Sound.ENTITY_PLAYER_ATTACK_CRIT, SoundCategory.PLAYERS, settings.soundVolume, 0.9f);
        if (settings.braceMessage) {
            p.sendActionBar(Component.text(mounted ? "Удар списом з коня!" : "Удар розбігу!", NamedTextColor.GOLD));
        }
    }

    /**
     * Звідки прийде удар найближчого ворога, що цілиться в нас, з погляду гравця.
     * Це напрямок, у який треба замахнутися мечем, щоб спарирувати.
     */
    private Direction enemyDirection(Player p) {
        if (!settings.enemyArrowEnabled || !data.enemyArrow(settings.enemyArrowEnabled)) return null;
        double range = settings.enemyArrowRange;
        Location mine = p.getEyeLocation();
        Player best = null;
        double bestDist = range;
        for (Entity e : p.getNearbyEntities(range, range, range)) {
            if (!(e instanceof Player o) || o.isDead() || o.getGameMode() == GameMode.SPECTATOR || !isActive(o)) continue;
            if (!isWeapon(o.getInventory().getItemInMainHand())) continue;
            Location theirs = o.getEyeLocation();
            Vector to = mine.toVector().subtract(theirs.toVector());
            double dist = to.length();
            if (dist < 0.1 || dist >= bestDist) continue;
            if (theirs.getDirection().dot(to.multiply(1.0 / dist)) < settings.enemyArrowCos) continue;
            best = o;
            bestDist = dist;
        }
        if (best == null) return null;
        Direction d = state(best).direction();
        return settings.parryMirror ? d.mirrorHorizontal() : d;
    }

    private void hideHud(Player p, AimState st) {
        if (st.hudShown) {
            hud.hide(p);
            st.hudShown = false;
            st.shownSword = null;
            st.shownShield = null;
            st.shownEnemy = null;
            st.shownLevel = -1;
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("§e/mbcombat <toggle|sensitivity|weapon|weapons|enemyarrow|reload>");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "toggle" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Тільки для гравців.");
                    return true;
                }
                UUID id = p.getUniqueId();
                boolean nowDisabled = !data.isDisabled(id);
                data.setDisabled(id, nowDisabled); // зберігається і після перезапуску сервера
                if (nowDisabled) {
                    hideHud(p, state(p));
                    p.sendMessage("§cMbCombat вимкнено.");
                } else {
                    p.sendMessage("§aMbCombat увімкнено.");
                }
            }
            case "sensitivity" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Тільки для гравців.");
                    return true;
                }
                handleSensitivity(p, args);
            }
            case "weapon" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Тільки для гравців.");
                    return true;
                }
                handleWeapon(p, args);
            }
            case "enemyarrow" -> {
                if (!sender.hasPermission("mbcombat.admin")) {
                    sender.sendMessage("§cНемає прав.");
                    return true;
                }
                if (args.length >= 2 && (args[1].equalsIgnoreCase("on") || args[1].equalsIgnoreCase("off"))) {
                    boolean on = args[1].equalsIgnoreCase("on");
                    data.setEnemyArrow(on);
                    sender.sendMessage(on ? "§aСтрілку напрямку удару ворога увімкнено для всіх."
                            : "§eСтрілку напрямку удару ворога вимкнено для всіх.");
                } else {
                    sender.sendMessage("§7Стрілка напрямку удару ворога: "
                            + (data.enemyArrow(settings.enemyArrowEnabled) ? "§aувімкнена" : "§cвимкнена")
                            + "§7. Змінити: §f/mbcombat enemyarrow <on|off>");
                }
            }
            case "weapons" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Тільки для гравців.");
                    return true;
                }
                if (!p.hasPermission("mbcombat.admin")) {
                    p.sendMessage("§cНемає прав.");
                    return true;
                }
                WeaponMenu.open(this, p);
            }
            case "reload" -> {
                if (!sender.hasPermission("mbcombat.admin")) {
                    sender.sendMessage("§cНемає прав.");
                    return true;
                }
                reloadConfig();
                settings = new Settings(getConfig());
                sender.sendMessage("§aКонфіг перезавантажено.");
            }
            default -> sender.sendMessage("§e/mbcombat <toggle|sensitivity|weapon|weapons|enemyarrow|reload>");
        }
        return true;
    }

    private static final String LORE_PREFIX = "§7Тип зброї: ";

    /** /mbcombat weapon <тип|none|list>: видає тип зброї предмету в руці. */
    private void handleWeapon(Player p, String[] args) {
        if (!p.hasPermission("mbcombat.admin")) {
            p.sendMessage("§cНемає прав.");
            return;
        }
        if (args.length < 2 || args[1].equalsIgnoreCase("list")) {
            p.sendMessage("§eТипи зброї (/mbcombat weapon <тип>, потримавши предмет у руці):");
            for (WeaponType w : settings.weapons.values()) {
                p.sendMessage("§7- §f" + w.id + " §7(" + w.name + "): шкода x" + fmt(w.damage)
                        + ", дальність " + fmt(w.reach)
                        + (w.twoHanded ? ", дві руки" : "") + (w.throwable ? ", метальна" : ""));
            }
            p.sendMessage("§7/mbcombat weapon none: прибрати тип зброї з предмета");
            return;
        }

        ItemStack item = p.getInventory().getItemInMainHand();
        if (item.getType().isAir()) {
            p.sendMessage("§cВізьміть предмет у руку.");
            return;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            p.sendMessage("§cЦьому предмету не можна видати тип зброї.");
            return;
        }

        String arg = args[1].toLowerCase();
        List<String> lore = meta.getLore() == null ? new ArrayList<>() : new ArrayList<>(meta.getLore());
        lore.removeIf(l -> l.startsWith(LORE_PREFIX));

        if (arg.equals("none") || arg.equals("remove") || arg.equals("clear")) {
            meta.getPersistentDataContainer().remove(weaponKey);
            meta.setLore(lore.isEmpty() ? null : lore);
            item.setItemMeta(meta);
            p.sendMessage("§aТип зброї прибрано з предмета.");
            return;
        }

        WeaponType w = settings.weapons.get(arg);
        if (w == null) {
            p.sendMessage("§cНевідомий тип §f" + arg + "§c. Список: §f/mbcombat weapon list");
            return;
        }
        meta.getPersistentDataContainer().set(weaponKey, PersistentDataType.STRING, w.id);
        lore.add(0, LORE_PREFIX + "§f" + w.name);
        meta.setLore(lore);
        if (!meta.hasDisplayName()) {
            meta.displayName(Component.text(w.name).decoration(TextDecoration.ITALIC, false));
        }
        item.setItemMeta(meta);
        p.sendMessage("§aПредмет тепер: §f" + w.name);
    }

    private void handleSensitivity(Player p, String[] args) {
        UUID id = p.getUniqueId();
        AimState st = state(p);
        double def = settings.sensitivity;

        if (args.length < 2) {
            Double own = data.sensitivity(id);
            p.sendMessage("§eЧутливість стрілки: §f" + fmt(own != null ? own : def)
                    + (own == null ? " §7(стандартна)" : " §7(стандартна: " + fmt(def) + ")"));
            p.sendMessage("§7Більше число = стрілка реагує на менші рухи камери. Діапазон "
                    + fmt(MIN_SENSITIVITY) + "–" + fmt(MAX_SENSITIVITY) + ".");
            p.sendMessage("§7/mbcombat sensitivity <число>  або  /mbcombat sensitivity reset");
            return;
        }

        String arg = args[1].toLowerCase();
        if (arg.equals("reset") || arg.equals("default")) {
            data.setSensitivity(id, null);
            st.sensitivityOverride = null;
            p.sendMessage("§aЧутливість скинуто до стандартної: §f" + fmt(def));
            return;
        }

        double value;
        try {
            value = Double.parseDouble(arg.replace(',', '.'));
        } catch (NumberFormatException ex) {
            p.sendMessage("§cВкажіть число, наприклад §f/mbcombat sensitivity 0.08§c, або §freset§c.");
            return;
        }
        if (!Double.isFinite(value) || value < MIN_SENSITIVITY || value > MAX_SENSITIVITY) {
            p.sendMessage("§cЧутливість має бути від " + fmt(MIN_SENSITIVITY) + " до " + fmt(MAX_SENSITIVITY) + ".");
            return;
        }
        data.setSensitivity(id, value);
        st.sensitivityOverride = value;
        p.sendMessage("§aЧутливість стрілки встановлено: §f" + fmt(value));
    }

    private static String fmt(double v) {
        return String.valueOf(Math.round(v * 1000.0) / 1000.0);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1) return List.of("toggle", "sensitivity", "weapon", "weapons", "enemyarrow", "reload");
        if (args.length == 2 && args[0].equalsIgnoreCase("enemyarrow")) return List.of("on", "off");
        if (args.length == 2 && args[0].equalsIgnoreCase("weapon")) {
            List<String> ids = new ArrayList<>(settings.weapons.keySet());
            ids.add("list");
            ids.add("none");
            return ids;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("sensitivity")) {
            return List.of("reset", "0.03", "0.06", "0.10", "0.15");
        }
        return List.of();
    }
}
