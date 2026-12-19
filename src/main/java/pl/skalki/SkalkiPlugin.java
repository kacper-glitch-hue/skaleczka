package pl.skalki;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class SkalkiPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final String PERM = "skalka.admin";
    private static final double DEFAULT_CHANCE = 10.0;
    private static final int GUI_DROP_SLOTS = 45;

    // ================= modele =================

    enum Mode { GROUND, INVENTORY }

    static final class Drop {
        final ItemStack item;
        double chance;

        Drop(ItemStack item, double chance) {
            this.item = item;
            this.chance = chance;
        }
    }

    static final class RockType {
        final String id;
        String display = "&6Skalka";
        double hp = 100;
        Mode mode = Mode.GROUND;
        int respawn = 0;
        int xp = 0;
        final List<Drop> drops = new ArrayList<>();

        RockType(String id) {
            this.id = id;
        }
    }

    static final class Pending {
        final long id;
        final String world;
        final double x, y, z;
        final String type;
        final long due;
        BukkitTask task;

        Pending(long id, String world, double x, double y, double z, String type, long due) {
            this.id = id;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.type = type;
            this.due = due;
        }
    }

    static final class DropGui {
        final RockType type;
        final Inventory inv;

        DropGui(RockType type) {
            this.type = type;
            this.inv = Bukkit.createInventory(null, 54, Component.text("Dropy skalki: " + type.id));
        }
    }

    // ================= stan =================

    private final Map<String, RockType> types = new LinkedHashMap<>();
    private final Map<UUID, Long> lastHit = new HashMap<>();
    private final Map<UUID, Map<UUID, Double>> damagers = new HashMap<>();
    private final Map<Long, Pending> pending = new HashMap<>();
    private final Map<Inventory, DropGui> guis = new HashMap<>();

    private NamespacedKey typeKey;
    private NamespacedKey hpKey;
    private File typesFile;
    private File pendingFile;
    private boolean pendingDirty;
    private long pendingIdGen = System.currentTimeMillis();

    // zbuforowane ustawienia
    private boolean regenEnabled;
    private long regenDelayMs;
    private double regenPercent;
    private boolean showBottom;
    private double minDamage;
    private boolean actionbar;
    private boolean particles;
    private boolean sounds;

    // ================= start / stop =================

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        typeKey = new NamespacedKey(this, "type");
        hpKey = new NamespacedKey(this, "hp");
        getDataFolder().mkdirs();
        typesFile = new File(getDataFolder(), "rocks.yml");
        pendingFile = new File(getDataFolder(), "respawns.yml");

        loadTypes();
        loadPending();

        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = getCommand("skalka");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        Bukkit.getScheduler().runTaskTimer(this, this::regenTick, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (pendingDirty) savePending();
        }, 600L, 600L);
    }

    @Override
    public void onDisable() {
        saveTypes();
        savePending();
    }

    private void loadSettings() {
        regenEnabled = getConfig().getBoolean("regen.enabled", true);
        regenDelayMs = Math.max(0, getConfig().getLong("regen.delay-seconds", 10)) * 1000L;
        regenPercent = getConfig().getDouble("regen.percent-per-second", 5);
        showBottom = getConfig().getBoolean("show-bottom", false);
        minDamage = getConfig().getDouble("min-damage", 1.0);
        actionbar = getConfig().getBoolean("actionbar", true);
        particles = getConfig().getBoolean("effects.particles", true);
        sounds = getConfig().getBoolean("effects.sounds", true);
    }

    // ================= pomocnicze =================

    private static Component color(String s) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s);
    }

    private static Component line(String s, NamedTextColor c) {
        return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
    }

    private static String fmt(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        return String.format(Locale.US, "%.1f", v);
    }

    private static boolean isAir(ItemStack it) {
        return it == null || it.getType().isAir();
    }

    private void msg(CommandSender s, String text) {
        s.sendMessage(color("&6[Skalki] &e" + text));
    }

    private boolean isRock(EnderCrystal c) {
        return c.getPersistentDataContainer().has(typeKey, PersistentDataType.STRING);
    }

    private String typeOf(EnderCrystal c) {
        return c.getPersistentDataContainer().get(typeKey, PersistentDataType.STRING);
    }

    private double hpOf(EnderCrystal c, RockType t) {
        Double v = c.getPersistentDataContainer().get(hpKey, PersistentDataType.DOUBLE);
        return v == null ? t.hp : v;
    }

    private Component nameOf(RockType t, double hp) {
        double pct = Math.max(0, Math.min(1, hp / t.hp));
        int segs = 10;
        int filled = (int) Math.ceil(pct * segs);
        String col = pct > 0.6 ? "&a" : pct > 0.3 ? "&e" : "&c";
        String s = t.display + " &7[" + col + "|".repeat(filled) + "&8" + "|".repeat(segs - filled)
                + "&7] &f" + fmt(hp) + "&7/&f" + fmt(t.hp);
        return color(s);
    }

    // ================= spawn / hit / destroy =================

    private EnderCrystal spawnRock(Location loc, RockType t) {
        World w = loc.getWorld();
        loc.getChunk(); // wymusza zaladowanie chunka
        return w.spawn(loc, EnderCrystal.class, c -> {
            c.setShowingBottom(showBottom);
            c.setBeamTarget(null);
            c.setPersistent(true);
            c.getPersistentDataContainer().set(typeKey, PersistentDataType.STRING, t.id);
            c.getPersistentDataContainer().set(hpKey, PersistentDataType.DOUBLE, t.hp);
            c.customName(nameOf(t, t.hp));
            c.setCustomNameVisible(true);
        });
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof EnderCrystal c)) return;
        if (!isRock(c)) return;

        // skalka NIGDY nie wybucha; jesli ktos inny juz anulowal (np. ochrona), zostaje anulowane
        boolean wasCancelled = e.isCancelled();
        e.setCancelled(true);
        if (wasCancelled) return;

        if (!(e instanceof EntityDamageByEntityEvent byEntity)) return;
        Player attacker = null;
        Entity d = byEntity.getDamager();
        if (d instanceof Player direct) {
            attacker = direct;
        } else if (d instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            attacker = shooter;
        }
        if (attacker == null) return;

        hit(c, attacker, e.getDamage());
    }

    private void hit(EnderCrystal c, Player p, double dmg) {
        if (dmg <= 0) return;
        RockType t = types.get(typeOf(c));
        if (t == null) return;

        dmg = Math.max(dmg, minDamage);
        double hp = Math.min(hpOf(c, t), t.hp);
        double dealt = Math.min(dmg, hp);

        UUID id = c.getUniqueId();
        damagers.computeIfAbsent(id, k -> new HashMap<>()).merge(p.getUniqueId(), dealt, Double::sum);
        lastHit.put(id, System.currentTimeMillis());

        hp -= dmg;
        if (hp <= 0) {
            destroy(c, t, p);
            return;
        }

        c.getPersistentDataContainer().set(hpKey, PersistentDataType.DOUBLE, hp);
        Component name = nameOf(t, hp);
        c.customName(name);

        Location eff = c.getLocation().add(0, 1, 0);
        World w = c.getWorld();
        if (particles) w.spawnParticle(Particle.CRIT, eff, 5, 0.4, 0.4, 0.4, 0.1);
        if (sounds) w.playSound(eff, Sound.BLOCK_STONE_HIT, 0.8f, 1.0f);
        if (actionbar) p.sendActionBar(name);
    }

    private void destroy(EnderCrystal c, RockType t, Player lastHitter) {
        UUID id = c.getUniqueId();
        Map<UUID, Double> dm = damagers.remove(id);
        lastHit.remove(id);

        Location loc = c.getLocation();
        World w = loc.getWorld();
        c.remove();

        // kto zadal najwiecej
        UUID topId = null;
        double topDmg = 0;
        if (dm != null) {
            for (Map.Entry<UUID, Double> en : dm.entrySet()) {
                if (en.getValue() > topDmg) {
                    topDmg = en.getValue();
                    topId = en.getKey();
                }
            }
        }
        Player top = topId == null ? null : Bukkit.getPlayer(topId);
        if (top == null) top = lastHitter;

        // losowanie dropow
        List<ItemStack> items = new ArrayList<>();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (Drop d : t.drops) {
            if (rnd.nextDouble() * 100.0 < d.chance) items.add(d.item.clone());
        }

        if (t.mode == Mode.INVENTORY && top != null && top.isOnline()) {
            Map<Integer, ItemStack> left = top.getInventory().addItem(items.toArray(new ItemStack[0]));
            for (ItemStack it : left.values()) w.dropItemNaturally(top.getLocation(), it);
            if (t.xp > 0) top.giveExp(t.xp);
            String raw = getConfig().getString("messages.inventory-drop", "");
            if (!raw.isEmpty()) top.sendMessage(color(raw));
        } else {
            for (ItemStack it : items) w.dropItemNaturally(loc, it);
            if (t.xp > 0) {
                int xp = t.xp;
                w.spawn(loc, ExperienceOrb.class, o -> o.setExperience(xp));
            }
        }

        // efekty
        if (particles) w.spawnParticle(Particle.CLOUD, loc.clone().add(0, 1, 0), 30, 0.6, 0.6, 0.6, 0.05);
        if (sounds) w.playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, 0.7f, 1.2f);

        // wiadomosc dla uczestnikow
        String raw = getConfig().getString("messages.destroyed", "");
        if (!raw.isEmpty() && dm != null && top != null) {
            String text = raw.replace("%type%", t.id)
                    .replace("%top%", top.getName())
                    .replace("%damage%", fmt(topDmg));
            for (UUID uid : dm.keySet()) {
                Player pl = Bukkit.getPlayer(uid);
                if (pl != null) pl.sendMessage(color(text));
            }
        }

        // respawn
        if (t.respawn > 0) {
            Pending pd = new Pending(++pendingIdGen, w.getName(), loc.getX(), loc.getY(), loc.getZ(),
                    t.id, System.currentTimeMillis() + t.respawn * 1000L);
            schedulePending(pd);
        }
    }

    // ================= regeneracja =================

    private void regenTick() {
        if (lastHit.isEmpty()) return;
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<UUID, Long>> it = lastHit.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Long> en = it.next();
            Entity ent = Bukkit.getEntity(en.getKey());
            if (!(ent instanceof EnderCrystal c) || !c.isValid()) {
                it.remove();
                damagers.remove(en.getKey());
                continue;
            }
            if (!regenEnabled || now - en.getValue() < regenDelayMs) continue;

            RockType t = types.get(typeOf(c));
            if (t == null) {
                it.remove();
                continue;
            }
            double hp = Math.min(hpOf(c, t), t.hp);
            hp = Math.min(t.hp, hp + t.hp * regenPercent / 100.0);
            c.getPersistentDataContainer().set(hpKey, PersistentDataType.DOUBLE, hp);
            c.customName(nameOf(t, hp));
            if (hp >= t.hp) {
                it.remove();
                damagers.remove(c.getUniqueId());
            }
        }
    }

    /** Po zaladowaniu chunka: uszkodzone skalki wracaja do systemu regeneracji. */
    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (!(en instanceof EnderCrystal c) || !isRock(c)) continue;
            RockType t = types.get(typeOf(c));
            if (t != null && hpOf(c, t) < t.hp) lastHit.putIfAbsent(c.getUniqueId(), 0L);
        }
    }

    // ================= respawny =================

    private void schedulePending(Pending p) {
        pending.put(p.id, p);
        pendingDirty = true;
        long delay = Math.max(1L, (p.due - System.currentTimeMillis()) / 50L);
        p.task = Bukkit.getScheduler().runTaskLater(this, () -> runPending(p), delay);
    }

    private void runPending(Pending p) {
        pending.remove(p.id);
        pendingDirty = true;
        World w = Bukkit.getWorld(p.world);
        RockType t = types.get(p.type);
        if (w == null || t == null) return;
        spawnRock(new Location(w, p.x, p.y, p.z), t);
    }

    private void loadPending() {
        if (!pendingFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(pendingFile);
        ConfigurationSection sec = y.getConfigurationSection("r");
        if (sec == null) return;
        for (String k : sec.getKeys(false)) {
            ConfigurationSection c = sec.getConfigurationSection(k);
            if (c == null) continue;
            Pending p = new Pending(++pendingIdGen, c.getString("world", "world"),
                    c.getDouble("x"), c.getDouble("y"), c.getDouble("z"),
                    c.getString("type", ""), c.getLong("due"));
            schedulePending(p);
        }
        pendingDirty = false;
    }

    private void savePending() {
        YamlConfiguration y = new YamlConfiguration();
        int i = 0;
        for (Pending p : pending.values()) {
            String b = "r." + (i++) + ".";
            y.set(b + "world", p.world);
            y.set(b + "x", p.x);
            y.set(b + "y", p.y);
            y.set(b + "z", p.z);
            y.set(b + "type", p.type);
            y.set(b + "due", p.due);
        }
        try {
            y.save(pendingFile);
            pendingDirty = false;
        } catch (IOException ex) {
            getLogger().warning("Nie zapisano respawns.yml: " + ex.getMessage());
        }
    }

    // ================= zapis / odczyt typow =================

    private void loadTypes() {
        types.clear();
        if (typesFile.exists()) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(typesFile);
            ConfigurationSection sec = y.getConfigurationSection("types");
            if (sec != null) {
                for (String id : sec.getKeys(false)) {
                    ConfigurationSection c = sec.getConfigurationSection(id);
                    if (c == null) continue;
                    RockType t = new RockType(id);
                    t.display = c.getString("display", t.display);
                    t.hp = Math.max(1, c.getDouble("hp", 100));
                    try {
                        t.mode = Mode.valueOf(c.getString("mode", "GROUND"));
                    } catch (IllegalArgumentException ex) {
                        t.mode = Mode.GROUND;
                    }
                    t.respawn = c.getInt("respawn", 0);
                    t.xp = c.getInt("xp", 0);
                    ConfigurationSection ds = c.getConfigurationSection("drops");
                    if (ds != null) {
                        for (String k : ds.getKeys(false)) {
                            ItemStack it = ds.getItemStack(k + ".item");
                            if (isAir(it)) continue;
                            t.drops.add(new Drop(it, ds.getDouble(k + ".chance", DEFAULT_CHANCE)));
                        }
                    }
                    types.put(id, t);
                }
            }
        }
        if (types.isEmpty()) {
            RockType t = new RockType("skalka");
            t.respawn = 30;
            types.put(t.id, t);
            saveTypes();
        }
    }

    private void saveTypes() {
        YamlConfiguration y = new YamlConfiguration();
        for (RockType t : types.values()) {
            String b = "types." + t.id + ".";
            y.set(b + "display", t.display);
            y.set(b + "hp", t.hp);
            y.set(b + "mode", t.mode.name());
            y.set(b + "respawn", t.respawn);
            y.set(b + "xp", t.xp);
            for (int i = 0; i < t.drops.size(); i++) {
                y.set(b + "drops." + i + ".item", t.drops.get(i).item);
                y.set(b + "drops." + i + ".chance", t.drops.get(i).chance);
            }
        }
        try {
            y.save(typesFile);
        } catch (IOException ex) {
            getLogger().warning("Nie zapisano rocks.yml: " + ex.getMessage());
        }
    }

    // ================= GUI dropow =================

    private void openGui(Player p, RockType t) {
        DropGui g = new DropGui(t);
        render(g);
        guis.put(g.inv, g);
        p.openInventory(g.inv);
    }

    private void render(DropGui g) {
        Inventory inv = g.inv;
        inv.clear();
        List<Drop> drops = g.type.drops;
        for (int i = 0; i < GUI_DROP_SLOTS && i < drops.size(); i++) {
            inv.setItem(i, guiItem(drops.get(i)));
        }
        for (int i = GUI_DROP_SLOTS; i < 54; i++) inv.setItem(i, filler());
        inv.setItem(49, infoItem(g.type));
    }

    private ItemStack guiItem(Drop d) {
        ItemStack it = d.item.clone();
        ItemMeta m = it.getItemMeta();
        if (m == null) return it;
        List<Component> lore = new ArrayList<>();
        List<Component> old = m.lore();
        if (old != null) lore.addAll(old);
        lore.add(Component.empty());
        lore.add(line("Szansa: " + fmt(d.chance) + "%", NamedTextColor.GOLD));
        lore.add(line("Ilosc dropu: " + d.item.getAmount(), NamedTextColor.YELLOW));
        lore.add(Component.empty());
        lore.add(line("LPM +1%  |  PPM -1%", NamedTextColor.GRAY));
        lore.add(line("Shift+LPM +10%  |  Shift+PPM -10%", NamedTextColor.GRAY));
        lore.add(line("Klawisz 1 / 2: +0,1% / -0,1%", NamedTextColor.GRAY));
        lore.add(line("Q: usun ten drop", NamedTextColor.RED));
        m.lore(lore);
        it.setItemMeta(m);
        return it;
    }

    private ItemStack filler() {
        ItemStack it = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text(" "));
        it.setItemMeta(m);
        return it;
    }

    private ItemStack infoItem(RockType t) {
        ItemStack it = new ItemStack(Material.BOOK);
        ItemMeta m = it.getItemMeta();
        m.displayName(line("Dropy: " + t.id, NamedTextColor.GOLD));
        m.lore(List.of(
                line("Tryb: " + (t.mode == Mode.GROUND ? "na ziemie" : "do eq (top damage)"), NamedTextColor.YELLOW),
                line("Dropow: " + t.drops.size() + "/" + GUI_DROP_SLOTS, NamedTextColor.YELLOW),
                Component.empty(),
                line("Dodaj drop: kliknij pusty slot trzymajac item", NamedTextColor.GRAY),
                line("lub Shift+klik na item w swoim ekwipunku.", NamedTextColor.GRAY),
                line("Ilosc dropu = ilosc w stacku.", NamedTextColor.GRAY),
                line("Zapis nastepuje po zamknieciu okna.", NamedTextColor.GRAY)
        ));
        it.setItemMeta(m);
        return it;
    }

    private static void adjust(Drop d, double delta) {
        double v = Math.round((d.chance + delta) * 10.0) / 10.0;
        d.chance = Math.max(0.1, Math.min(100.0, v));
    }

    @EventHandler
    public void onGuiClick(InventoryClickEvent e) {
        if (guis.isEmpty()) return;
        Inventory top = e.getView().getTopInventory();
        DropGui gui = guis.get(top);
        if (gui == null) return;

        if (e.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            e.setCancelled(true);
            return;
        }
        Inventory clicked = e.getClickedInventory();
        if (clicked == null) {
            e.setCancelled(true);
            return;
        }

        if (clicked == top) {
            e.setCancelled(true);
            int slot = e.getSlot();
            if (slot < 0 || slot >= GUI_DROP_SLOTS) return;
            List<Drop> drops = gui.type.drops;

            if (slot < drops.size()) {
                Drop d = drops.get(slot);
                switch (e.getClick()) {
                    case LEFT -> adjust(d, 1);
                    case RIGHT -> adjust(d, -1);
                    case SHIFT_LEFT -> adjust(d, 10);
                    case SHIFT_RIGHT -> adjust(d, -10);
                    case NUMBER_KEY -> {
                        int b = e.getHotbarButton();
                        if (b == 0) adjust(d, 0.1);
                        else if (b == 1) adjust(d, -0.1);
                        else return;
                    }
                    case DROP, CONTROL_DROP -> drops.remove(slot);
                    default -> {
                        return;
                    }
                }
                render(gui);
            } else {
                ItemStack cur = e.getCursor();
                if (!isAir(cur)) {
                    drops.add(new Drop(cur.clone(), DEFAULT_CHANCE));
                    render(gui);
                }
            }
        } else if (e.isShiftClick()) {
            e.setCancelled(true);
            ItemStack it = e.getCurrentItem();
            if (!isAir(it) && gui.type.drops.size() < GUI_DROP_SLOTS) {
                gui.type.drops.add(new Drop(it.clone(), DEFAULT_CHANCE));
                render(gui);
            }
        }
    }

    @EventHandler
    public void onGuiDrag(InventoryDragEvent e) {
        if (guis.isEmpty()) return;
        Inventory top = e.getView().getTopInventory();
        if (!guis.containsKey(top)) return;
        for (int raw : e.getRawSlots()) {
            if (raw < top.getSize()) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onGuiClose(InventoryCloseEvent e) {
        if (guis.isEmpty()) return;
        if (guis.remove(e.getInventory()) != null) saveTypes();
    }

    // ================= komendy =================

    private EnderCrystal lookedRock(Player p) {
        Location eye = p.getEyeLocation();
        RayTraceResult r = p.getWorld().rayTraceEntities(eye, eye.getDirection(), 10, 0.6,
                en -> en instanceof EnderCrystal ec && isRock(ec));
        if (r == null || !(r.getHitEntity() instanceof EnderCrystal c)) return null;
        return c;
    }

    private RockType needType(CommandSender s, String[] a, int idx) {
        if (a.length <= idx) {
            msg(s, "Podaj nazwe typu skalki. Lista: /skalka list");
            return null;
        }
        RockType t = types.get(a[idx].toLowerCase(Locale.ROOT));
        if (t == null) msg(s, "Nie ma takiego typu. Lista: /skalka list");
        return t;
    }

    private void help(CommandSender s) {
        msg(s, "Komendy skalek:");
        s.sendMessage(color("&e/skalka list &7- lista typow"));
        s.sendMessage(color("&e/skalka newtype <typ> [hp] &7- nowy typ"));
        s.sendMessage(color("&e/skalka hp <typ> <hp> &7- ustaw HP"));
        s.sendMessage(color("&e/skalka drop <typ> &7- GUI z dropami i procentami"));
        s.sendMessage(color("&e/skalka mode <typ> <ziemia|eq> &7- gdzie ida dropy"));
        s.sendMessage(color("&e/skalka respawn <typ> <sek> &7- czas odrodzenia (0 = brak)"));
        s.sendMessage(color("&e/skalka xp <typ> <ilosc> &7- XP za zniszczenie"));
        s.sendMessage(color("&e/skalka name <typ> <nazwa> &7- nazwa nad skalka (kolory &)"));
        s.sendMessage(color("&e/skalka spawn <typ> &7- postaw skalke tam gdzie patrzysz"));
        s.sendMessage(color("&e/skalka remove &7- usun skalke na ktora patrzysz"));
        s.sendMessage(color("&e/skalka info &7- info o skalce na ktora patrzysz"));
        s.sendMessage(color("&e/skalka reload &7- przeladuj config.yml"));
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (!s.hasPermission(PERM)) {
            msg(s, "&cBrak uprawnien.");
            return true;
        }
        if (a.length == 0) {
            help(s);
            return true;
        }

        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "list" -> {
                for (RockType t : types.values()) {
                    s.sendMessage(color("&6" + t.id + " &7- HP &e" + fmt(t.hp)
                            + "&7, tryb &e" + (t.mode == Mode.GROUND ? "ziemia" : "eq")
                            + "&7, respawn &e" + t.respawn + "s&7, dropow &e" + t.drops.size()
                            + "&7, XP &e" + t.xp));
                }
            }
            case "newtype" -> {
                if (a.length < 2) {
                    msg(s, "Uzycie: /skalka newtype <typ> [hp]");
                    return true;
                }
                String id = a[1].toLowerCase(Locale.ROOT);
                if (!id.matches("[a-z0-9_-]{1,24}")) {
                    msg(s, "Nazwa typu: 1-24 znaki, litery bez polskich znakow, cyfry, _ lub -.");
                    return true;
                }
                if (types.containsKey(id)) {
                    msg(s, "Taki typ juz istnieje.");
                    return true;
                }
                RockType t = new RockType(id);
                if (a.length >= 3) {
                    try {
                        t.hp = Math.max(1, Double.parseDouble(a[2]));
                    } catch (NumberFormatException ex) {
                        msg(s, "HP musi byc liczba.");
                        return true;
                    }
                }
                types.put(id, t);
                saveTypes();
                msg(s, "Utworzono typ &6" + id + "&e (HP " + fmt(t.hp) + "). Ustaw dropy: /skalka drop " + id);
            }
            case "hp" -> {
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                if (a.length < 3) {
                    msg(s, "Uzycie: /skalka hp <typ> <hp>");
                    return true;
                }
                try {
                    t.hp = Math.max(1, Double.parseDouble(a[2]));
                } catch (NumberFormatException ex) {
                    msg(s, "HP musi byc liczba.");
                    return true;
                }
                saveTypes();
                msg(s, "HP typu &6" + t.id + "&e ustawione na " + fmt(t.hp) + ".");
            }
            case "mode" -> {
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                if (a.length < 3) {
                    msg(s, "Uzycie: /skalka mode <typ> <ziemia|eq>");
                    return true;
                }
                Mode m = switch (a[2].toLowerCase(Locale.ROOT)) {
                    case "ground", "ziemia", "podloga" -> Mode.GROUND;
                    case "inventory", "eq", "ekwipunek" -> Mode.INVENTORY;
                    default -> null;
                };
                if (m == null) {
                    msg(s, "Tryb: ziemia albo eq.");
                    return true;
                }
                t.mode = m;
                saveTypes();
                msg(s, "Tryb dropu typu &6" + t.id + "&e: " + (m == Mode.GROUND
                        ? "na ziemie." : "do eq gracza z najwiekszymi obrazeniami."));
            }
            case "respawn" -> {
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                if (a.length < 3) {
                    msg(s, "Uzycie: /skalka respawn <typ> <sekundy>");
                    return true;
                }
                try {
                    t.respawn = Math.max(0, Integer.parseInt(a[2]));
                } catch (NumberFormatException ex) {
                    msg(s, "Sekundy musza byc liczba.");
                    return true;
                }
                saveTypes();
                msg(s, "Respawn typu &6" + t.id + "&e: " + (t.respawn == 0 ? "wylaczony." : t.respawn + " s."));
            }
            case "xp" -> {
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                if (a.length < 3) {
                    msg(s, "Uzycie: /skalka xp <typ> <ilosc>");
                    return true;
                }
                try {
                    t.xp = Math.max(0, Integer.parseInt(a[2]));
                } catch (NumberFormatException ex) {
                    msg(s, "Ilosc musi byc liczba.");
                    return true;
                }
                saveTypes();
                msg(s, "XP typu &6" + t.id + "&e: " + t.xp + ".");
            }
            case "name" -> {
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                if (a.length < 3) {
                    msg(s, "Uzycie: /skalka name <typ> <nazwa z kolorami &>");
                    return true;
                }
                t.display = String.join(" ", java.util.Arrays.copyOfRange(a, 2, a.length));
                saveTypes();
                msg(s, "Nazwa typu &6" + t.id + "&e: " + t.display + " &e(nowe skalki)");
            }
            case "drop" -> {
                if (!(s instanceof Player p)) {
                    msg(s, "Tylko gracz.");
                    return true;
                }
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                openGui(p, t);
            }
            case "spawn" -> {
                if (!(s instanceof Player p)) {
                    msg(s, "Tylko gracz.");
                    return true;
                }
                RockType t = needType(s, a, 1);
                if (t == null) return true;
                Location loc;
                RayTraceResult r = p.rayTraceBlocks(12);
                if (r != null && r.getHitBlock() != null && r.getHitBlockFace() != null) {
                    Block b = r.getHitBlock().getRelative(r.getHitBlockFace());
                    loc = b.getLocation().add(0.5, 0, 0.5);
                } else {
                    loc = p.getLocation().getBlock().getLocation().add(0.5, 0, 0.5);
                }
                spawnRock(loc, t);
                msg(s, "Postawiono skalke &6" + t.id + "&e.");
            }
            case "remove" -> {
                if (!(s instanceof Player p)) {
                    msg(s, "Tylko gracz.");
                    return true;
                }
                EnderCrystal c = lookedRock(p);
                if (c == null) {
                    msg(s, "Patrz na skalke (do 10 blokow).");
                    return true;
                }
                lastHit.remove(c.getUniqueId());
                damagers.remove(c.getUniqueId());
                c.remove();
                msg(s, "Usunieto skalke.");
            }
            case "info" -> {
                if (!(s instanceof Player p)) {
                    msg(s, "Tylko gracz.");
                    return true;
                }
                EnderCrystal c = lookedRock(p);
                if (c == null) {
                    msg(s, "Patrz na skalke (do 10 blokow).");
                    return true;
                }
                RockType t = types.get(typeOf(c));
                if (t == null) {
                    msg(s, "Skalka ma nieznany typ: " + typeOf(c));
                    return true;
                }
                msg(s, "Typ &6" + t.id + "&e, HP &6" + fmt(Math.min(hpOf(c, t), t.hp)) + "&e/&6" + fmt(t.hp));
            }
            case "reload" -> {
                reloadConfig();
                loadSettings();
                msg(s, "Przeladowano config.yml.");
            }
            default -> help(s);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        if (!s.hasPermission(PERM)) return List.of();
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            for (String x : List.of("list", "newtype", "hp", "drop", "mode", "respawn", "xp", "name",
                    "spawn", "remove", "info", "reload")) {
                if (x.startsWith(a[0].toLowerCase(Locale.ROOT))) out.add(x);
            }
        } else if (a.length == 2 && List.of("hp", "drop", "mode", "respawn", "xp", "name", "spawn")
                .contains(a[0].toLowerCase(Locale.ROOT))) {
            for (String id : types.keySet()) {
                if (id.startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(id);
            }
        } else if (a.length == 3 && a[0].equalsIgnoreCase("mode")) {
            for (String x : List.of("ziemia", "eq")) {
                if (x.startsWith(a[2].toLowerCase(Locale.ROOT))) out.add(x);
            }
        }
        return out;
    }
}
