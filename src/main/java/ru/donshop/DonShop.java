package ru.donshop;

import net.md_5.bungee.api.ChatColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.FireworkEffectMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DonShop 2.0 — сферы, которые дают эффекты, пока лежат в ЛЕВОЙ руке.
 * Магазин делается в DeluxeMenus, покупка выдаёт предмет командой:
 *   /sphere give <ник> <id_сферы>
 * Совместимость: Spigot/Paper 1.16.5 и новее.
 */
public class DonShop extends JavaPlugin implements Listener, TabExecutor {

    /** Эффект выдаётся на 15 сек и обновляется, пока сфера в руке. */
    private static final int EFFECT_TICKS = 300;
    /** Обновляем, когда осталось меньше этого (ночное зрение мигает при < 200). */
    private static final int REFRESH_BELOW = 240;

    private static final String[][] EFFECT_ALIASES = {
            {"INCREASE_DAMAGE", "STRENGTH"},
            {"FAST_DIGGING", "HASTE"},
            {"SLOW_DIGGING", "MINING_FATIGUE"},
            {"JUMP", "JUMP_BOOST"},
            {"DAMAGE_RESISTANCE", "RESISTANCE"},
            {"SLOW", "SLOWNESS"},
            {"CONFUSION", "NAUSEA"},
            {"HEAL", "INSTANT_HEALTH"},
            {"HARM", "INSTANT_DAMAGE"}
    };
    private static final Pattern URL_PATTERN = Pattern.compile("\"url\"\\s*:\\s*\"([^\"]+)\"");

    private static class Sphere {
        String id;
        String name;
        String hex;
        String texture;
        List<String> lore = new ArrayList<>();
        Map<PotionEffectType, Integer> effects = new LinkedHashMap<>();
    }

    private static class Kit {
        String id;
        String name;
        Material icon;
        int slot;
        long cooldown;
        String permission = "";
        List<String> description = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        List<Map<String, Object>> items = new ArrayList<>();
    }

    private static class KitHolder implements InventoryHolder {
        Inventory inventory;
        final Map<Integer, String> slots = new HashMap<>();

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final Map<String, Kit> kits = new LinkedHashMap<>();
    private FileConfiguration kitsConfig;
    private File dataFile;
    private FileConfiguration data;

    private NamespacedKey sphereKey;
    private final Map<String, Sphere> spheres = new LinkedHashMap<>();
    private final Map<UUID, Set<PotionEffectType>> applied = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        sphereKey = new NamespacedKey(this, "sphere");
        loadSpheres();
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        loadKits();

        getCommand("sphere").setExecutor(this);
        getCommand("sphere").setTabCompleter(this);
        getCommand("kit").setExecutor(this);
        getCommand("kit").setTabCompleter(this);
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 10L, 10L);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) clearApplied(p);
    }

    // ---------- Загрузка сфер ----------

    private void loadSpheres() {
        spheres.clear();
        ConfigurationSection sec = getConfig().getConfigurationSection("spheres");
        if (sec == null) return;
        for (String id : sec.getKeys(false)) {
            ConfigurationSection s = sec.getConfigurationSection(id);
            if (s == null) continue;
            Sphere sp = new Sphere();
            sp.id = id.toLowerCase();
            sp.name = s.getString("name", id);
            sp.hex = s.getString("color", "#FFFFFF");
            sp.texture = s.getString("texture", "").trim();
            sp.lore = s.getStringList("lore");
            for (String raw : s.getStringList("effects")) {
                // формат ТИП:УРОВЕНЬ (третье число — старые секунды — игнорируем)
                String[] p = raw.split(":");
                if (p.length < 2) continue;
                PotionEffectType type = findEffect(p[0]);
                if (type == null) {
                    getLogger().warning("Неизвестный эффект: " + p[0]);
                    continue;
                }
                try {
                    sp.effects.put(type, Math.max(0, Integer.parseInt(p[1].trim()) - 1));
                } catch (NumberFormatException ex) {
                    getLogger().warning("Неверный формат эффекта: " + raw);
                }
            }
            spheres.put(sp.id, sp);
        }
    }

    // ---------- Эффекты в левой руке ----------

    private Sphere getHeld(Player p) {
        ItemStack item = p.getInventory().getItemInOffHand();
        if (item == null || !item.hasItemMeta()) return null;
        String id = item.getItemMeta().getPersistentDataContainer().get(sphereKey, PersistentDataType.STRING);
        if (id == null) return null;
        return spheres.get(id.toLowerCase());
    }

    private void tick() {
        for (Player p : Bukkit.getOnlinePlayers()) update(p);
    }

    private void update(Player p) {
        Sphere held = getHeld(p);
        Set<PotionEffectType> needed = held == null
                ? Collections.<PotionEffectType>emptySet() : held.effects.keySet();
        Set<PotionEffectType> prev = applied.get(p.getUniqueId());

        // Снимаем то, что выдавали раньше, а теперь не нужно
        if (prev != null) {
            for (PotionEffectType t : prev) {
                if (!needed.contains(t)) {
                    PotionEffect cur = p.getPotionEffect(t);
                    if (cur != null && cur.getDuration() <= EFFECT_TICKS) p.removePotionEffect(t);
                }
            }
        }

        if (held == null) {
            applied.remove(p.getUniqueId());
            return;
        }

        for (Map.Entry<PotionEffectType, Integer> e : held.effects.entrySet()) {
            PotionEffectType type = e.getKey();
            int amp = e.getValue();
            boolean ours = prev != null && prev.contains(type);
            PotionEffect cur = p.getPotionEffect(type);
            boolean need = cur == null
                    || cur.getAmplifier() < amp
                    || (cur.getAmplifier() > amp && ours)
                    || (cur.getAmplifier() == amp && cur.getDuration() < REFRESH_BELOW);
            if (need) {
                p.addPotionEffect(new PotionEffect(type, EFFECT_TICKS, amp, false, false, true), true);
            }
        }
        applied.put(p.getUniqueId(), new HashSet<PotionEffectType>(needed));
    }

    private void clearApplied(Player p) {
        Set<PotionEffectType> prev = applied.remove(p.getUniqueId());
        if (prev == null) return;
        for (PotionEffectType t : prev) {
            PotionEffect cur = p.getPotionEffect(t);
            if (cur != null && cur.getDuration() <= EFFECT_TICKS) p.removePotionEffect(t);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        clearApplied(e.getPlayer());
    }

    /** Голову-сферу нельзя поставить блоком. */
    @EventHandler
    public void onPlace(BlockPlaceEvent e) {
        ItemStack item = e.getItemInHand();
        if (item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(sphereKey, PersistentDataType.STRING)) {
            e.setCancelled(true);
        }
    }


    // ================= КИТЫ =================

    private void loadKits() {
        kits.clear();
        File f = new File(getDataFolder(), "kits.yml");
        if (!f.exists()) saveResource("kits.yml", false);
        kitsConfig = YamlConfiguration.loadConfiguration(f);
        ConfigurationSection sec = kitsConfig.getConfigurationSection("kits");
        if (sec == null) return;
        for (String id : sec.getKeys(false)) {
            ConfigurationSection s = sec.getConfigurationSection(id);
            if (s == null) continue;
            Kit k = new Kit();
            k.id = id.toLowerCase();
            k.name = s.getString("name", id);
            Material icon = Material.matchMaterial(s.getString("icon", "CHEST"));
            k.icon = icon != null ? icon : Material.CHEST;
            k.slot = s.getInt("slot", 11);
            k.cooldown = s.getLong("cooldown", 1500L);
            k.permission = s.getString("permission", "");
            k.description = s.getStringList("description");
            k.commands = s.getStringList("commands");
            for (Map<?, ?> raw : s.getMapList("items")) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : raw.entrySet()) m.put(String.valueOf(e.getKey()), e.getValue());
                k.items.add(m);
            }
            kits.put(k.id, k);
        }
    }

    private boolean kitCommand(CommandSender sender, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("pvp") || args[0].equalsIgnoreCase("menu")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("Только для игроков.");
                return true;
            }
            Player p = (Player) sender;
            if (!p.hasPermission("donshop.kit")) {
                p.sendMessage(kitMsg("no-permission", "&cУ вас нет доступа к этому киту."));
                return true;
            }
            openKitMenu(p);
            return true;
        }
        if (!sender.hasPermission("donshop.admin")) {
            sender.sendMessage(msg("no-permission", "&cУ вас нет прав."));
            return true;
        }
        String sub = args[0].toLowerCase();
        if (sub.equals("reload")) {
            reloadConfig();
            loadSpheres();
            loadKits();
            sender.sendMessage(msg("reloaded", "&aКонфиг перезагружен."));
            return true;
        }
        if (sub.equals("reset")) {
            if (args.length < 2) {
                sender.sendMessage(color("&e/kit reset <ник> [кит]"));
                return true;
            }
            @SuppressWarnings("deprecation")
            OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
            String base = "cooldowns." + target.getUniqueId();
            if (args.length >= 3) data.set(base + "." + args[2].toLowerCase(), null);
            else data.set(base, null);
            saveData();
            sender.sendMessage(color("&aОткат сброшен для " + args[1]));
            return true;
        }
        sender.sendMessage(color("&e/kit pvp &7| &e/kit reload &7| &e/kit reset <ник> [кит]"));
        return true;
    }

    private void saveData() {
        try {
            data.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Не удалось сохранить data.yml: " + ex.getMessage());
        }
    }

    private String kitMsg(String key, String def) {
        return color(kitsConfig.getString("messages." + key, def));
    }

    private long nextTime(Player p, Kit k) {
        return data.getLong("cooldowns." + p.getUniqueId() + "." + k.id, 0L);
    }

    private static String fmt(long ms) {
        long s = (ms + 999) / 1000;
        long m = s / 60;
        s = s % 60;
        return m > 0 ? m + "м " + s + "с" : s + "с";
    }

    private void openKitMenu(Player p) {
        int size = kitsConfig.getInt("menu-size", 27);
        KitHolder holder = new KitHolder();
        Inventory inv = Bukkit.createInventory(holder, size, color(kitsConfig.getString("menu-title", "&8Наборы")));
        holder.inventory = inv;

        ItemStack pane = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
        ItemMeta pm = pane.getItemMeta();
        pm.setDisplayName(" ");
        pane.setItemMeta(pm);
        for (int i = 0; i < size; i++) inv.setItem(i, pane);

        for (Kit k : kits.values()) {
            if (k.slot < 0 || k.slot >= size) continue;
            inv.setItem(k.slot, kitIcon(p, k));
            holder.slots.put(k.slot, k.id);
        }
        p.openInventory(inv);
    }

    private ItemStack kitIcon(Player p, Kit k) {
        ItemStack it = new ItemStack(k.icon);
        ItemMeta meta = it.getItemMeta();
        meta.setDisplayName(color(k.name));
        List<String> lore = new ArrayList<>();
        lore.add("");
        for (String d : k.description) lore.add(color(d));
        lore.add("");
        lore.add(color("&7Содержимое:"));
        for (ItemStack item : buildKitItems(k, false)) lore.add(itemLabel(item));
        lore.add("");
        long left = nextTime(p, k) - System.currentTimeMillis();
        if (!k.permission.isEmpty() && !p.hasPermission(k.permission)) {
            lore.add(color("&c&lНет доступа"));
        } else if (left <= 0 || p.hasPermission("donshop.kit.bypass")) {
            lore.add(color("&a&lНажмите, чтобы получить"));
        } else {
            lore.add(color("&cДоступно через: &f" + fmt(left)));
        }
        meta.setLore(lore);
        for (String flagName : Arrays.asList("HIDE_ATTRIBUTES", "HIDE_POTION_EFFECTS")) {
            try {
                meta.addItemFlags(ItemFlag.valueOf(flagName));
            } catch (IllegalArgumentException ignored) {
                // нет такого флага
            }
        }
        it.setItemMeta(meta);
        return it;
    }

    private String itemLabel(ItemStack item) {
        String name;
        ItemMeta meta = item.getItemMeta();
        if (meta != null && meta.hasDisplayName()) {
            name = meta.getDisplayName();
        } else {
            name = item.getType().name().toLowerCase().replace('_', ' ');
        }
        String res = color("&8- &f") + name;
        if (item.getAmount() > 1) res += color(" &7x" + item.getAmount());
        return res;
    }

    private void claim(Player p, Kit k) {
        if (!k.permission.isEmpty() && !p.hasPermission(k.permission)) {
            p.sendMessage(kitMsg("no-permission", "&cУ вас нет доступа к этому киту."));
            return;
        }
        long now = System.currentTimeMillis();
        long left = nextTime(p, k) - now;
        if (left > 0 && !p.hasPermission("donshop.kit.bypass")) {
            p.sendMessage(kitMsg("cooldown", "&cКит будет доступен через &e%time%").replace("%time%", fmt(left)));
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }

        List<ItemStack> items = buildKitItems(k, true);
        int need = 0;
        for (ItemStack it : items) {
            int max = Math.max(1, it.getMaxStackSize());
            need += (it.getAmount() + max - 1) / max;
        }
        int free = 0;
        for (ItemStack s : p.getInventory().getStorageContents()) {
            if (s == null || s.getType() == Material.AIR) free++;
        }
        if (free < need) {
            p.sendMessage(kitMsg("no-space", "&cОсвободите минимум &e%slots% &cслотов в инвентаре!")
                    .replace("%slots%", String.valueOf(need)));
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }

        for (ItemStack it : items) {
            Map<Integer, ItemStack> rest = p.getInventory().addItem(it);
            for (ItemStack r : rest.values()) p.getWorld().dropItemNaturally(p.getLocation(), r);
        }
        for (String command : k.commands) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command.replace("%player%", p.getName()));
        }

        data.set("cooldowns." + p.getUniqueId() + "." + k.id, now + k.cooldown * 1000L);
        saveData();

        p.sendMessage(kitMsg("claimed", "&aВы получили %kit%&a!").replace("%kit%", color(k.name)));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
        openKitMenu(p);
    }

    @EventHandler
    public void onKitClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof KitHolder)) return;
        e.setCancelled(true);
        if (e.getClickedInventory() == null || e.getClickedInventory() != e.getInventory()) return;
        KitHolder h = (KitHolder) e.getInventory().getHolder();
        String id = h.slots.get(e.getSlot());
        if (id == null) return;
        Kit k = kits.get(id);
        if (k == null) return;
        claim((Player) e.getWhoClicked(), k);
    }

    @EventHandler
    public void onKitDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof KitHolder) e.setCancelled(true);
    }

    // ---------- Предметы кита ----------

    private List<ItemStack> buildKitItems(Kit k, boolean warn) {
        List<ItemStack> out = new ArrayList<>();
        for (Map<String, Object> m : k.items) {
            ItemStack it = buildKitItem(m, warn);
            if (it != null) out.add(it);
        }
        return out;
    }

    private ItemStack buildKitItem(Map<String, Object> m, boolean warn) {
        int amount = Math.max(1, toInt(m.get("amount"), 1));

        if (m.containsKey("sphere")) {
            Sphere s = spheres.get(String.valueOf(m.get("sphere")).toLowerCase());
            if (s == null) {
                if (warn) getLogger().warning("В ките указана неизвестная сфера: " + m.get("sphere"));
                return null;
            }
            ItemStack sp = buildItem(s);
            sp.setAmount(amount);
            return sp;
        }

        Material mat = Material.matchMaterial(String.valueOf(m.get("material")));
        if (mat == null) {
            if (warn) getLogger().warning("В ките неизвестный предмет: " + m.get("material"));
            return null;
        }
        ItemStack it = new ItemStack(mat, amount);
        ItemMeta meta = it.getItemMeta();
        if (meta == null) return it;

        if (m.get("name") != null) meta.setDisplayName(color(String.valueOf(m.get("name"))));
        List<String> loreRaw = toStrList(m.get("lore"));
        if (!loreRaw.isEmpty()) {
            List<String> lore = new ArrayList<>();
            for (String l : loreRaw) lore.add(color(l));
            meta.setLore(lore);
        }
        for (String raw : toStrList(m.get("enchants"))) {
            String[] p = raw.split(":");
            if (p.length < 2) continue;
            Enchantment ench = findEnchant(p[0]);
            if (ench == null) {
                if (warn) getLogger().warning("Неизвестное зачарование: " + p[0]);
                continue;
            }
            try {
                meta.addEnchant(ench, Integer.parseInt(p[1].trim()), true);
            } catch (NumberFormatException ex) {
                if (warn) getLogger().warning("Неверный уровень зачарования: " + raw);
            }
        }
        if (Boolean.TRUE.equals(m.get("unbreakable"))) meta.setUnbreakable(true);

        if (meta instanceof PotionMeta) {
            PotionMeta pot = (PotionMeta) meta;
            if (m.get("color") != null) pot.setColor(parseColor(String.valueOf(m.get("color"))));
            for (String raw : toStrList(m.get("effects"))) {
                String[] p = raw.split(":");
                if (p.length < 3) continue;
                PotionEffectType type = findEffect(p[0]);
                if (type == null) {
                    if (warn) getLogger().warning("Неизвестный эффект в зелье: " + p[0]);
                    continue;
                }
                try {
                    int lvl = Math.max(1, Integer.parseInt(p[1].trim()));
                    int ticks = Integer.parseInt(p[2].trim()) * 20;
                    pot.addCustomEffect(new PotionEffect(type, ticks, lvl - 1), true);
                } catch (NumberFormatException ex) {
                    if (warn) getLogger().warning("Неверный формат эффекта зелья: " + raw);
                }
            }
        }
        it.setItemMeta(meta);
        return it;
    }

    @SuppressWarnings("deprecation")
    private Enchantment findEnchant(String name) {
        String key = name.trim().toLowerCase();
        try {
            Enchantment e = Enchantment.getByKey(NamespacedKey.minecraft(key));
            if (e != null) return e;
        } catch (Throwable ignored) {
            // пробуем другой способ
        }
        try {
            Object reg = Class.forName("org.bukkit.Registry").getField("ENCHANTMENT").get(null);
            Object e = Class.forName("org.bukkit.Registry").getMethod("get", NamespacedKey.class)
                    .invoke(reg, NamespacedKey.minecraft(key));
            if (e instanceof Enchantment) return (Enchantment) e;
        } catch (Throwable ignored) {
            // пробуем старое имя
        }
        try {
            return Enchantment.getByName(name.trim().toUpperCase());
        } catch (Throwable t) {
            return null;
        }
    }

    private static int toInt(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static List<String> toStrList(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List) {
            for (Object x : (List<?>) o) out.add(String.valueOf(x));
        }
        return out;
    }

    // ---------- Предмет ----------

    private ItemStack buildItem(Sphere s) {
        ItemStack item;
        ItemMeta meta;
        if (!s.texture.isEmpty()) {
            item = new ItemStack(Material.PLAYER_HEAD);
            SkullMeta skull = (SkullMeta) item.getItemMeta();
            if (!applyTexture(skull, s.texture)) {
                getLogger().warning("Не удалось применить текстуру для сферы " + s.id);
            }
            meta = skull;
        } else {
            item = new ItemStack(Material.FIREWORK_STAR);
            FireworkEffectMeta fw = (FireworkEffectMeta) item.getItemMeta();
            fw.setEffect(FireworkEffect.builder().withColor(parseColor(s.hex)).build());
            meta = fw;
        }

        meta.setDisplayName(ChatColor.of(s.hex) + "" + ChatColor.BOLD + s.name);
        List<String> lore = new ArrayList<>();
        lore.add("");
        for (String line : s.lore) lore.add(color(line));
        lore.add("");
        lore.add(color(getConfig().getString("messages.hand-hint",
                "&7Возьмите в &fлевую руку&7, чтобы получить эффекты")));
        meta.setLore(lore);

        for (String flagName : Arrays.asList("HIDE_ATTRIBUTES", "HIDE_POTION_EFFECTS", "HIDE_ADDITIONAL_TOOLTIP")) {
            try {
                meta.addItemFlags(ItemFlag.valueOf(flagName));
            } catch (IllegalArgumentException ignored) {
                // флага нет в этой версии
            }
        }
        meta.getPersistentDataContainer().set(sphereKey, PersistentDataType.STRING, s.id);
        item.setItemMeta(meta);
        return item;
    }

    // ---------- Команды ----------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (cmd.getName().equalsIgnoreCase("kit")) return kitCommand(sender, args);
        if (!sender.hasPermission("donshop.admin")) {
            sender.sendMessage(msg("no-permission", "&cУ вас нет прав."));
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage(color("&e/sphere give <ник> <сфера> [кол-во] &7| &e/sphere list &7| &e/sphere reload"));
            return true;
        }
        String sub = args[0].toLowerCase();

        if (sub.equals("reload")) {
            reloadConfig();
            loadSpheres();
            loadKits();
            sender.sendMessage(msg("reloaded", "&aКонфиг перезагружен."));
            return true;
        }

        if (sub.equals("list")) {
            sender.sendMessage(color("&eСферы: &f" + String.join(", ", spheres.keySet())));
            return true;
        }

        if (sub.equals("give")) {
            if (args.length < 3) {
                sender.sendMessage(color("&e/sphere give <ник> <сфера> [кол-во]"));
                return true;
            }
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(msg("player-offline", "&cИгрок не в сети."));
                return true;
            }
            Sphere s = spheres.get(args[2].toLowerCase());
            if (s == null) {
                sender.sendMessage(msg("unknown-sphere", "&cТакой сферы нет. Список: /sphere list"));
                return true;
            }
            int amount = 1;
            if (args.length > 3) {
                try {
                    amount = Math.max(1, Math.min(64, Integer.parseInt(args[3])));
                } catch (NumberFormatException ignored) {
                    amount = 1;
                }
            }
            ItemStack item = buildItem(s);
            item.setAmount(amount);
            Map<Integer, ItemStack> left = target.getInventory().addItem(item);
            for (ItemStack rest : left.values()) {
                target.getWorld().dropItemNaturally(target.getLocation(), rest);
            }
            sender.sendMessage(msg("given", "&aВыдана сфера %sphere% &aигроку %player%")
                    .replace("%sphere%", ChatColor.of(s.hex) + s.name)
                    .replace("%player%", target.getName()));
            return true;
        }

        sender.sendMessage(color("&e/sphere give <ник> <сфера> [кол-во] &7| &e/sphere list &7| &e/sphere reload"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (cmd.getName().equalsIgnoreCase("kit")) {
            if (args.length == 1) {
                List<String> all = new ArrayList<>(Arrays.asList("pvp"));
                if (sender.hasPermission("donshop.admin")) all.addAll(Arrays.asList("reload", "reset"));
                for (String s : all) if (s.startsWith(args[0].toLowerCase())) out.add(s);
            } else if (args.length == 2 && args[0].equalsIgnoreCase("reset") && sender.hasPermission("donshop.admin")) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getName().toLowerCase().startsWith(args[1].toLowerCase())) out.add(p.getName());
                }
            } else if (args.length == 3 && args[0].equalsIgnoreCase("reset") && sender.hasPermission("donshop.admin")) {
                for (String id : kits.keySet()) if (id.startsWith(args[2].toLowerCase())) out.add(id);
            }
            return out;
        }
        if (!sender.hasPermission("donshop.admin")) return out;
        if (args.length == 1) {
            for (String s : Arrays.asList("give", "list", "reload")) {
                if (s.startsWith(args[0].toLowerCase())) out.add(s);
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase().startsWith(args[1].toLowerCase())) out.add(p.getName());
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("give")) {
            for (String id : spheres.keySet()) {
                if (id.startsWith(args[2].toLowerCase())) out.add(id);
            }
        }
        return out;
    }

    // ---------- Текстуры голов (eyJ... или ссылка) ----------

    private boolean applyTexture(SkullMeta meta, String value) {
        String base64 = value;
        String url = null;

        if (value.startsWith("http")) {
            url = value;
            String json = "{\"textures\":{\"SKIN\":{\"url\":\"" + value + "\"}}}";
            base64 = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        } else {
            try {
                String json = new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
                Matcher m = URL_PATTERN.matcher(json);
                if (m.find()) url = m.group(1);
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }

        UUID id = UUID.nameUUIDFromBytes(base64.getBytes(StandardCharsets.UTF_8));

        // 1) Bukkit PlayerProfile API (1.18.1+)
        if (url != null) {
            try {
                Class<?> profileClass = Class.forName("org.bukkit.profile.PlayerProfile");
                Class<?> texturesClass = Class.forName("org.bukkit.profile.PlayerTextures");
                Object profile = Bukkit.class.getMethod("createPlayerProfile", UUID.class, String.class)
                        .invoke(null, id, "DonShop");
                Object textures = profileClass.getMethod("getTextures").invoke(profile);
                texturesClass.getMethod("setSkin", URL.class).invoke(textures, new URL(url));
                profileClass.getMethod("setTextures", texturesClass).invoke(profile, textures);
                SkullMeta.class.getMethod("setOwnerProfile", profileClass).invoke(meta, profile);
                return true;
            } catch (Throwable ignored) {
                // старая версия — пробуем GameProfile
            }
        }

        // 2) GameProfile (1.16.5 – 1.18.0)
        try {
            Class<?> gameProfile = Class.forName("com.mojang.authlib.GameProfile");
            Class<?> property = Class.forName("com.mojang.authlib.properties.Property");
            Object profile = gameProfile.getConstructor(UUID.class, String.class).newInstance(id, "DonShop");
            Object props = gameProfile.getMethod("getProperties").invoke(profile);
            Object prop = property.getConstructor(String.class, String.class).newInstance("textures", base64);
            Class.forName("com.google.common.collect.Multimap")
                    .getMethod("put", Object.class, Object.class).invoke(props, "textures", prop);
            Field f = meta.getClass().getDeclaredField("profile");
            f.setAccessible(true);
            f.set(meta, profile);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------- Утилиты ----------

    @SuppressWarnings("deprecation")
    private PotionEffectType findEffect(String name) {
        String up = name.trim().toUpperCase();
        PotionEffectType t = PotionEffectType.getByName(up);
        if (t != null) return t;
        for (String[] group : EFFECT_ALIASES) {
            if (Arrays.asList(group).contains(up)) {
                for (String alt : group) {
                    t = PotionEffectType.getByName(alt);
                    if (t != null) return t;
                }
            }
        }
        return null;
    }

    private String msg(String key, String def) {
        return color(getConfig().getString("messages." + key, def));
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private static Color parseColor(String hex) {
        try {
            return Color.fromRGB(Integer.parseInt(hex.replace("#", ""), 16));
        } catch (Exception e) {
            return Color.WHITE;
        }
    }
}
