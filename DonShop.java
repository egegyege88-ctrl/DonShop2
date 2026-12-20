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
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.FireworkEffectMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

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

    private NamespacedKey sphereKey;
    private final Map<String, Sphere> spheres = new LinkedHashMap<>();
    private final Map<UUID, Set<PotionEffectType>> applied = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        sphereKey = new NamespacedKey(this, "sphere");
        loadSpheres();

        getCommand("sphere").setExecutor(this);
        getCommand("sphere").setTabCompleter(this);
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
