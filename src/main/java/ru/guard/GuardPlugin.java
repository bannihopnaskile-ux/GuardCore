package ru.guard;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class GuardPlugin extends JavaPlugin implements Listener {

    /** Состояние античита для одного игрока. */
    private static class State {
        double vl;            // очки нарушений
        int airTicks;         // сколько движений подряд в воздухе без падения
        long lastExempt;      // когда последний раз было "законное" ускорение (урон, телепорт...)
        int swings;           // взмахи рукой за текущую секунду
        long swingWindow;     // начало текущей секунды
    }

    private final Map<UUID, State> states = new HashMap<>();
    private final Map<UUID, Scoreboard> boards = new HashMap<>();
    private File dataFile;
    private YamlConfiguration data;

    private static final List<String> MUTED_COMMANDS = Arrays.asList(
            "me", "say", "msg", "tell", "w", "whisper", "r", "reply", "t", "m");

    // ------------------------------------------------------------------ запуск

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);

        Bukkit.getPluginManager().registerEvents(this, this);

        // очки нарушений уменьшаются на 1 каждые 10 секунд
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (State s : states.values()) {
                s.vl = Math.max(0, s.vl - 1);
            }
        }, 200L, 200L);

        // табло справа и таб обновляются раз в секунду
        Bukkit.getScheduler().runTaskTimer(this, this::updateBoards, 20L, 20L);

        getLogger().info("GuardCore включён.");
    }

    private synchronized void save() {
        try {
            data.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Не удалось сохранить data.yml: " + ex.getMessage());
        }
    }

    private State st(Player p) {
        return states.computeIfAbsent(p.getUniqueId(), k -> new State());
    }

    // ------------------------------------------------------------ время и формат

    /** Возвращает миллисекунды; 0 = навсегда; -1 = не удалось разобрать. */
    private long parseDuration(String s) {
        if (s == null) return -1;
        s = s.toLowerCase();
        if (s.equals("perm") || s.equals("permanent") || s.equals("forever")) return 0;
        if (s.length() < 2) return -1;
        char unit = s.charAt(s.length() - 1);
        long num;
        try {
            num = Long.parseLong(s.substring(0, s.length() - 1));
        } catch (NumberFormatException ex) {
            return -1;
        }
        if (num <= 0) return -1;
        switch (unit) {
            case 's': return num * 1000L;
            case 'm': return num * 60_000L;
            case 'h': return num * 3_600_000L;
            case 'd': return num * 86_400_000L;
            case 'w': return num * 7 * 86_400_000L;
            default: return -1;
        }
    }

    private String fmt(long ms) {
        long s = ms / 1000;
        long d = s / 86400; s %= 86400;
        long h = s / 3600; s %= 3600;
        long m = s / 60; s %= 60;
        StringBuilder sb = new StringBuilder();
        if (d > 0) sb.append(d).append("д ");
        if (h > 0) sb.append(h).append("ч ");
        if (m > 0) sb.append(m).append("м ");
        if (sb.length() == 0) sb.append(s).append("с");
        return sb.toString().trim();
    }

    // -------------------------------------------------------------- баны и муты

    /** Есть ли активная запись по пути; просроченные удаляются. */
    private synchronized boolean active(String path) {
        if (!data.contains(path)) return false;
        long until = data.getLong(path + ".until", 0);
        if (until != 0 && until < System.currentTimeMillis()) {
            data.set(path, null);
            save();
            return false;
        }
        return true;
    }

    private synchronized String remaining(String path) {
        long until = data.getLong(path + ".until", 0);
        return until == 0 ? "навсегда" : fmt(until - System.currentTimeMillis());
    }

    private void doBan(UUID id, String name, long durMs, String reason) {
        synchronized (this) {
            String p = "bans." + id;
            data.set(p + ".name", name);
            data.set(p + ".until", durMs == 0 ? 0 : System.currentTimeMillis() + durMs);
            data.set(p + ".reason", reason);
            save();
        }
        Player online = Bukkit.getPlayer(id);
        if (online != null) {
            online.kickPlayer(banMessage(id));
        }
    }

    private synchronized String banMessage(UUID id) {
        String p = "bans." + id;
        return ChatColor.RED + "Вы забанены\n" + ChatColor.GRAY + "Причина: " + ChatColor.WHITE
                + data.getString(p + ".reason", "-") + "\n" + ChatColor.GRAY + "Срок: "
                + ChatColor.WHITE + remaining(p);
    }

    private void doMute(UUID id, String name, long durMs, String reason) {
        synchronized (this) {
            String p = "mutes." + id;
            data.set(p + ".name", name);
            data.set(p + ".until", durMs == 0 ? 0 : System.currentTimeMillis() + durMs);
            data.set(p + ".reason", reason);
            save();
        }
        Player online = Bukkit.getPlayer(id);
        if (online != null) {
            online.sendMessage(ChatColor.RED + "Вас замутили. Срок: " + remaining("mutes." + id)
                    + ". Причина: " + reason);
        }
    }

    @EventHandler
    public void onPreLogin(AsyncPlayerPreLoginEvent e) {
        String p = "bans." + e.getUniqueId();
        if (active(p)) {
            e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, banMessage(e.getUniqueId()));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent e) {
        String p = "mutes." + e.getPlayer().getUniqueId();
        if (active(p)) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(ChatColor.RED + "Вы в муте. Осталось: " + remaining(p));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommandWhileMuted(PlayerCommandPreprocessEvent e) {
        String msg = e.getMessage().toLowerCase();
        String cmd = msg.substring(1).split(" ")[0];
        if (cmd.contains(":")) cmd = cmd.substring(cmd.indexOf(':') + 1);
        if (!MUTED_COMMANDS.contains(cmd)) return;
        String p = "mutes." + e.getPlayer().getUniqueId();
        if (active(p)) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(ChatColor.RED + "Вы в муте. Осталось: " + remaining(p));
        }
    }

    // --------------------------------------------------------------------- спавн

    private synchronized Location getSpawn() {
        if (!data.contains("spawn.world")) return null;
        World w = Bukkit.getWorld(data.getString("spawn.world", ""));
        if (w == null) return null;
        return new Location(w, data.getDouble("spawn.x"), data.getDouble("spawn.y"),
                data.getDouble("spawn.z"), (float) data.getDouble("spawn.yaw"),
                (float) data.getDouble("spawn.pitch"));
    }

    private void setSpawn(Location l) {
        synchronized (this) {
            data.set("spawn.world", l.getWorld().getName());
            data.set("spawn.x", l.getX());
            data.set("spawn.y", l.getY());
            data.set("spawn.z", l.getZ());
            data.set("spawn.yaw", l.getYaw());
            data.set("spawn.pitch", l.getPitch());
            save();
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        st(p).lastExempt = System.currentTimeMillis();
        updateBoards();
        enforceFly(p);
        Location spawn = getSpawn();
        if (spawn == null) return;
        boolean always = getConfig().getBoolean("spawn-on-every-join", false);
        if (always || !p.hasPlayedBefore()) {
            Bukkit.getScheduler().runTaskLater(this, () -> p.teleport(spawn), 1L);
        }
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Location spawn = getSpawn();
        if (spawn != null && !e.isBedSpawn() && !e.isAnchorSpawn()) {
            e.setRespawnLocation(spawn);
        }
        st(e.getPlayer()).lastExempt = System.currentTimeMillis();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        states.remove(e.getPlayer().getUniqueId());
        boards.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------- античит

    private boolean bypass(Player p) {
        return p.hasPermission("guard.bypass");
    }

    /** Игроки, которым движение проверять не нужно или нельзя. */
    private boolean moveExempt(Player p) {
        if (bypass(p)) return true;
        GameMode gm = p.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) return true;
        if (p.getAllowFlight() || p.isFlying() || p.isGliding() || p.isInsideVehicle()
                || p.isRiptiding() || p.isDead()) return true;
        return p.hasPotionEffect(PotionEffectType.LEVITATION)
                || p.hasPotionEffect(PotionEffectType.SLOW_FALLING)
                || p.hasPotionEffect(PotionEffectType.JUMP_BOOST);
    }

    private void markExempt(Player p) {
        st(p).lastExempt = System.currentTimeMillis();
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent e) { markExempt(e.getPlayer()); }

    @EventHandler
    public void onVelocity(PlayerVelocityEvent e) { markExempt(e.getPlayer()); }

    @EventHandler
    public void onToggleFlight(PlayerToggleFlightEvent e) { markExempt(e.getPlayer()); }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player) markExempt((Player) e.getEntity());
    }

    private boolean onGround(Location l) {
        double[] off = {-0.31, 0, 0.31};
        if (!l.getBlock().isPassable()) return true;
        for (double ox : off) {
            for (double oz : off) {
                if (!l.clone().add(ox, -0.3, oz).getBlock().isPassable()) return true;
            }
        }
        return false;
    }

    private boolean specialNear(Player p) {
        Block feet = p.getLocation().getBlock();
        Block[] check = {feet, feet.getRelative(0, 1, 0), feet.getRelative(0, -1, 0),
                feet.getRelative(0, -2, 0)};
        for (Block b : check) {
            String n = b.getType().name();
            if (n.contains("WATER") || n.contains("LAVA") || n.contains("LADDER")
                    || n.contains("VINE") || n.contains("WEB") || n.contains("SCAFFOLDING")
                    || n.contains("BUBBLE") || n.contains("HONEY") || n.contains("SLIME")
                    || n.contains("POWDER_SNOW") || n.contains("TWISTING")
                    || n.contains("WEEPING")) {
                return true;
            }
        }
        for (Entity en : p.getNearbyEntities(1.2, 1.6, 1.2)) {
            String t = en.getType().name();
            if (t.contains("BOAT") || t.contains("MINECART") || t.equals("SHULKER")) return true;
        }
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null || from.getWorld() != to.getWorld()) return;

        State s = st(p);
        if (moveExempt(p)) {
            s.airTicks = 0;
            return;
        }
        if (System.currentTimeMillis() - s.lastExempt < 2000) {
            s.airTicks = 0;
            return;
        }

        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double dy = to.getY() - from.getY();
        double h = Math.sqrt(dx * dx + dz * dz);

        // --- скорость
        if (getConfig().getBoolean("checks.speed", true)) {
            double limit = 0.95;
            PotionEffect sp = p.getPotionEffect(PotionEffectType.SPEED);
            if (sp != null) limit += 0.2 * (sp.getAmplifier() + 1);
            if (h > limit) {
                flag(p, s, 2, "speed " + String.format("%.2f", h));
            }
        }

        // --- полёт
        if (getConfig().getBoolean("checks.fly", true)) {
            if (onGround(to) || specialNear(p)) {
                s.airTicks = 0;
                return;
            }
            if (dy > -0.04) {
                s.airTicks++;
            } else {
                s.airTicks = Math.max(0, s.airTicks - 2);
            }
            if (s.airTicks > 14) {
                flag(p, s, 3, "fly");
                s.airTicks = 0;
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player)) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        if (!getConfig().getBoolean("checks.reach", true)) return;
        Player p = (Player) e.getDamager();
        if (bypass(p) || p.getGameMode() == GameMode.CREATIVE) return;

        BoundingBox bb = e.getEntity().getBoundingBox();
        Vector eye = p.getEyeLocation().toVector();
        double cx = Math.max(bb.getMinX(), Math.min(eye.getX(), bb.getMaxX()));
        double cy = Math.max(bb.getMinY(), Math.min(eye.getY(), bb.getMaxY()));
        double cz = Math.max(bb.getMinZ(), Math.min(eye.getZ(), bb.getMaxZ()));
        double d = eye.distance(new Vector(cx, cy, cz));
        if (d > 4.6) {
            flag(p, st(p), 3, "reach " + String.format("%.1f", d));
        }
    }

    @EventHandler
    public void onSwing(PlayerAnimationEvent e) {
        if (!getConfig().getBoolean("checks.cps", true)) return;
        Player p = e.getPlayer();
        if (bypass(p)) return;
        State s = st(p);
        long now = System.currentTimeMillis();
        if (now - s.swingWindow >= 1000) {
            s.swingWindow = now;
            s.swings = 0;
        }
        if (++s.swings > 22) {
            flag(p, s, 2, "cps");
            s.swings = 0;
        }
    }

    private void flag(Player p, State s, double weight, String what) {
        s.vl += weight;
        getLogger().info(p.getName() + " подозрение: " + what + " (очки " + s.vl + ")");
        for (Player a : Bukkit.getOnlinePlayers()) {
            if (level(a) >= 5 || a.hasPermission("guard.alerts")) {
                a.sendMessage(ChatColor.GOLD + "[Античит] " + ChatColor.WHITE + p.getName()
                        + ChatColor.GRAY + " " + what + " (" + (int) s.vl + "/"
                        + (int) getConfig().getDouble("ban-threshold", 30) + ")");
            }
        }
        if (s.vl >= getConfig().getDouble("ban-threshold", 30)) {
            s.vl = 0;
            long dur = parseDuration(getConfig().getString("ban-duration", "5d"));
            if (dur < 0) dur = 5 * 86_400_000L;
            doBan(p.getUniqueId(), p.getName(), dur, "Подозрение на читы (" + what + ")");
            Bukkit.broadcast(ChatColor.RED + "Игрок " + p.getName()
                    + " забанен античитом.", "guard.alerts");
        }
    }

    // ------------------------------------------------------------------- команды

    // -------------------------------------------------------------------- валюта

    private synchronized long getBal(UUID id) {
        String path = "balances." + id;
        if (!data.contains(path)) return getConfig().getLong("currency.start-balance", 0);
        return data.getLong(path);
    }

    private void setBal(UUID id, long v) {
        synchronized (this) {
            data.set("balances." + id, Math.max(0, v));
            save();
        }
    }

    private String money(long v) {
        return String.format(Locale.US, "%,d", v).replace(',', ' ')
                + getConfig().getString("currency.symbol", "$");
    }

    /** -1 = не число или слишком большое. */
    private long parseAmount(String s) {
        try {
            long v = Long.parseLong(s);
            if (v < 0 || v > 1_000_000_000_000L) return -1;
            return v;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    // ------------------------------------------------------------ табло и таб

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private static final int LINES = 8;

    @SuppressWarnings("deprecation")
    private void setupBoard(Player p) {
        Scoreboard sb = Bukkit.getScoreboardManager().getNewScoreboard();
        Objective obj = sb.registerNewObjective("guard", "dummy",
                color(getConfig().getString("scoreboard.title", "&6&lМОЙ СЕРВЕР")));
        obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        for (int i = 0; i < LINES; i++) {
            Team t = sb.registerNewTeam("l" + i);
            String entry = ChatColor.values()[i] + "" + ChatColor.RESET;
            t.addEntry(entry);
            obj.getScore(entry).setScore(LINES - i);
        }
        boards.put(p.getUniqueId(), sb);
        p.setScoreboard(sb);
    }

    private void updateBoard(Player p) {
        Scoreboard sb = boards.get(p.getUniqueId());
        if (sb == null) return;
        String[] lines = {
                "",
                "&7Ник: &f" + p.getName(),
                "&7Ранг: " + prefixRaw(p).trim(),
                "&7Баланс: &a" + money(getBal(p.getUniqueId())),
                "&7Онлайн: &f" + Bukkit.getOnlinePlayers().size(),
                "&7Пинг: &f" + p.getPing() + " мс",
                " ",
                getConfig().getString("scoreboard.footer", "&eplay.example.ru")
        };
        for (int i = 0; i < LINES; i++) {
            Team t = sb.getTeam("l" + i);
            if (t != null) t.setPrefix(color(lines[i]));
        }
    }

    private void updateBoards() {
        boolean sbOn = getConfig().getBoolean("scoreboard.enabled", true);
        String online = String.valueOf(Bukkit.getOnlinePlayers().size());
        String header = color(getConfig().getString("tab.header", "&6&lМОЙ СЕРВЕР"));
        String footer = color(getConfig().getString("tab.footer", "&7Онлайн: &f{online}")
                .replace("{online}", online));
        for (Player p : Bukkit.getOnlinePlayers()) {
            String pre = color(prefixRaw(p));
            p.setDisplayName(pre + p.getName() + ChatColor.RESET);
            p.setPlayerListName(pre + p.getName());
            if (sbOn) {
                if (!boards.containsKey(p.getUniqueId())) setupBoard(p);
                updateBoard(p);
            }
            p.setPlayerListHeaderFooter(header, footer);
        }
    }

    // ------------------------------------------------- ранги, префиксы, киты

    /** ключ, название, префикс по умолчанию. Порядок = от слабого к сильному. */
    private static final String[][] RANKS = {
            {"novice", "Новичок", "&7[Новичок] &7"},
            {"dragon", "Дракон", "&6[Дракон] &f"},
            {"leviathan", "Левиафан", "&5[Левиафан] &f"},
            {"phoenix", "Феникс", "&c[Феникс] &f"},
            {"cerberus", "Цербер", "&b[Цербер] &f"},
            {"titan", "Титан", "&9[Титан] &f"},
            {"olympian", "Олимпиец", "&c&l[Олимпиец] &c"}
    };

    /** ключ, название, минимальный уровень, перезарядка в минутах (-1 = один раз). */
    private static final String[][] KITS = {
            {"start", "Старт", "1", "90"},
            {"dragon", "Когти дракона", "2", "720"},
            {"leviathan", "Глубина", "3", "1440"},
            {"phoenix", "Возрождение", "4", "1440"},
            {"cerberus", "Страж врат", "5", "1440"},
            {"titan", "Гнев титана", "6", "1440"}
    };

    private final Map<String, Long> cooldowns = new HashMap<>();

    private int rankIndex(String key) {
        for (int i = 0; i < RANKS.length; i++) {
            if (RANKS[i][0].equals(key)) return i;
        }
        return 0;
    }

    private int findRank(String q) {
        q = q.toLowerCase();
        for (int i = 0; i < RANKS.length; i++) {
            if (RANKS[i][0].equals(q) || RANKS[i][1].toLowerCase().equals(q)) return i;
        }
        return -1;
    }

    private synchronized String storedRank(UUID id) {
        return data.getString("ranks." + id);
    }

    private String rankKey(Player p) {
        String k = storedRank(p.getUniqueId());
        if (k != null) return k;
        return p.hasPermission("guard.admin") ? "olympian" : "novice";
    }

    /** Уровень 1..7. Операторы всегда на максимуме. */
    private int level(Player p) {
        if (p.hasPermission("guard.admin")) return RANKS.length;
        return rankIndex(rankKey(p)) + 1;
    }

    private int levelOf(UUID id) {
        Player online = Bukkit.getPlayer(id);
        if (online != null) return level(online);
        String k = storedRank(id);
        return k == null ? 1 : rankIndex(k) + 1;
    }

    private String prefixRaw(Player p) {
        int i = rankIndex(rankKey(p));
        return getConfig().getString("ranks." + RANKS[i][0] + ".prefix", RANKS[i][2]);
    }

    /** Обычные игроки не могут писать в чат названия префиксов, например [Олимпиец]. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onFakePrefix(AsyncPlayerChatEvent e) {
        Player p = e.getPlayer();
        if (level(p) >= RANKS.length) return;
        String m = e.getMessage().toLowerCase().replace(" ", "");
        for (String[] r : RANKS) {
            String tag = "[" + r[1].toLowerCase() + "]";
            if (m.contains(tag) || m.contains("(" + r[1].toLowerCase() + ")")
                    || m.contains("{" + r[1].toLowerCase() + "}")) {
                e.setCancelled(true);
                p.sendMessage(ChatColor.RED + "Нельзя писать названия префиксов в чате.");
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChatFormat(AsyncPlayerChatEvent e) {
        e.setFormat("%1$s" + ChatColor.GRAY + ": " + ChatColor.WHITE + "%2$s");
    }

    private boolean needLevel(CommandSender s, int lvl) {
        if (!(s instanceof Player)) return true;
        if (level((Player) s) >= lvl) return true;
        s.sendMessage(ChatColor.RED + "Недостаточно прав. Нужен ранг: " + RANKS[lvl - 1][1] + " или выше.");
        return false;
    }

    private Player playerOnly(CommandSender s) {
        if (s instanceof Player) return (Player) s;
        s.sendMessage("Только для игроков.");
        return null;
    }

    /** Нельзя наказать игрока с таким же или более высоким рангом (кроме Олимпийца). */
    private boolean canPunish(CommandSender s, OfflinePlayer t) {
        if (!(s instanceof Player)) return true;
        int sl = level((Player) s);
        if (sl >= RANKS.length) return true;
        if (levelOf(t.getUniqueId()) >= sl) {
            s.sendMessage(ChatColor.RED + "Нельзя наказать игрока с таким же или более высоким рангом.");
            return false;
        }
        return true;
    }

    /** Лимиты: мут Цербер до 1ч, Титан до 1д; бан Титан до 3д; Олимпиец без лимита. */
    private boolean durOk(CommandSender s, long dur, boolean ban) {
        if (!(s instanceof Player)) return true;
        int l = level((Player) s);
        if (l >= RANKS.length) return true;
        long hour = 3_600_000L;
        long day = 86_400_000L;
        long max;
        if (ban) {
            max = l >= 6 ? 3 * day : 0;
        } else {
            max = l >= 6 ? day : (l >= 5 ? hour : 0);
        }
        long eff = dur == 0 ? Long.MAX_VALUE : dur;
        if (eff <= max) return true;
        s.sendMessage(ChatColor.RED + "Ваш максимум: " + (max == 0 ? "нельзя" : fmt(max)));
        return false;
    }

    private boolean cooldownOk(Player p, String name, long ms) {
        if (level(p) >= RANKS.length) return true;
        String k = p.getUniqueId() + ":" + name;
        long now = System.currentTimeMillis();
        Long last = cooldowns.get(k);
        if (last != null && now - last < ms) {
            p.sendMessage(ChatColor.RED + "Подождите ещё " + fmt(ms - (now - last)) + ".");
            return false;
        }
        cooldowns.put(k, now);
        return true;
    }

    private void enforceFly(Player p) {
        if (level(p) >= 2) return;
        GameMode gm = p.getGameMode();
        if ((gm == GameMode.SURVIVAL || gm == GameMode.ADVENTURE) && p.getAllowFlight()) {
            p.setFlying(false);
            p.setAllowFlight(false);
        }
    }

    @SuppressWarnings("deprecation")
    private void healFull(Player p) {
        p.setHealth(p.getMaxHealth());
        p.setFoodLevel(20);
        p.setFireTicks(0);
    }

    // ---- киты

    private ItemStack item(Material m, int n) {
        return new ItemStack(m, n);
    }

    private ItemStack ench(Material m, String key, int lvl) {
        ItemStack i = new ItemStack(m);
        if (lvl > 0) {
            Enchantment e = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(key));
            if (e != null) i.addUnsafeEnchantment(e, lvl);
        }
        return i;
    }

    private ItemStack gear(Material m, String... specs) {
        ItemStack i = new ItemStack(m);
        for (String sp : specs) {
            String[] kv = sp.split(":");
            Enchantment e = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(kv[0]));
            if (e != null) i.addUnsafeEnchantment(e, Integer.parseInt(kv[1]));
        }
        return i;
    }

    private void armorSet(List<ItemStack> l, String mat, String... specs) {
        for (String part : new String[]{"HELMET", "CHESTPLATE", "LEGGINGS", "BOOTS"}) {
            l.add(gear(Material.valueOf(mat + "_" + part), specs));
        }
    }

    private List<ItemStack> kitItems(String key) {
        List<ItemStack> l = new ArrayList<>();
        switch (key) {
            case "start":
                l.add(item(Material.STONE_SWORD, 1));
                l.add(item(Material.STONE_PICKAXE, 1));
                l.add(item(Material.STONE_AXE, 1));
                l.add(item(Material.STONE_SHOVEL, 1));
                l.add(item(Material.COOKED_BEEF, 16));
                l.add(item(Material.TORCH, 64));
                l.add(item(Material.RED_BED, 1));
                l.add(item(Material.CRAFTING_TABLE, 1));
                l.add(item(Material.FURNACE, 1));
                l.add(item(Material.COAL, 16));
                l.add(item(Material.OAK_LOG, 32));
                l.add(item(Material.WATER_BUCKET, 1));
                l.add(item(Material.EXPERIENCE_BOTTLE, 8));
                break;
            case "dragon":
                armorSet(l, "IRON", "protection:3", "unbreaking:2");
                l.add(gear(Material.IRON_SWORD, "sharpness:2", "unbreaking:2"));
                l.add(gear(Material.IRON_PICKAXE, "efficiency:3", "unbreaking:2"));
                l.add(gear(Material.IRON_AXE, "efficiency:3", "unbreaking:2"));
                l.add(item(Material.COOKED_BEEF, 64));
                l.add(item(Material.GOLDEN_APPLE, 4));
                l.add(item(Material.ENDER_PEARL, 4));
                l.add(item(Material.EXPERIENCE_BOTTLE, 16));
                l.add(item(Material.WATER_BUCKET, 1));
                break;
            case "leviathan":
                armorSet(l, "DIAMOND", "protection:3", "unbreaking:3");
                l.add(gear(Material.DIAMOND_SWORD, "sharpness:3", "unbreaking:3"));
                l.add(gear(Material.DIAMOND_PICKAXE, "efficiency:4", "unbreaking:3"));
                l.add(gear(Material.DIAMOND_AXE, "efficiency:4", "unbreaking:3"));
                l.add(item(Material.GOLDEN_APPLE, 16));
                l.add(item(Material.ENDER_PEARL, 8));
                l.add(item(Material.TOTEM_OF_UNDYING, 1));
                l.add(item(Material.EXPERIENCE_BOTTLE, 32));
                l.add(item(Material.COOKED_BEEF, 64));
                l.add(item(Material.WATER_BUCKET, 1));
                break;
            case "phoenix":
                armorSet(l, "DIAMOND", "protection:3", "unbreaking:3", "mending:1");
                l.add(gear(Material.DIAMOND_SWORD, "sharpness:4", "unbreaking:3"));
                l.add(gear(Material.ELYTRA, "unbreaking:3", "mending:1"));
                l.add(item(Material.FIREWORK_ROCKET, 64));
                l.add(item(Material.FIREWORK_ROCKET, 64));
                l.add(item(Material.GOLDEN_APPLE, 16));
                l.add(item(Material.ENCHANTED_GOLDEN_APPLE, 2));
                l.add(item(Material.TOTEM_OF_UNDYING, 2));
                l.add(item(Material.ENDER_PEARL, 16));
                l.add(item(Material.EXPERIENCE_BOTTLE, 64));
                l.add(item(Material.COOKED_BEEF, 64));
                break;
            case "cerberus":
                armorSet(l, "DIAMOND", "protection:4", "unbreaking:3", "mending:1");
                l.add(gear(Material.DIAMOND_SWORD, "sharpness:5", "unbreaking:3", "fire_aspect:1"));
                l.add(gear(Material.BOW, "power:5", "punch:2", "unbreaking:3", "infinity:1"));
                l.add(item(Material.ARROW, 64));
                l.add(gear(Material.SHIELD, "unbreaking:3"));
                l.add(item(Material.GOLDEN_APPLE, 32));
                l.add(item(Material.ENCHANTED_GOLDEN_APPLE, 4));
                l.add(item(Material.TOTEM_OF_UNDYING, 2));
                l.add(item(Material.ENDER_PEARL, 16));
                l.add(item(Material.EXPERIENCE_BOTTLE, 64));
                l.add(item(Material.GOLDEN_CARROT, 64));
                break;
            case "titan":
                armorSet(l, "NETHERITE", "protection:4", "unbreaking:3", "mending:1");
                l.add(gear(Material.NETHERITE_SWORD, "sharpness:5", "unbreaking:3", "mending:1",
                        "fire_aspect:2", "looting:3", "sweeping_edge:3"));
                l.add(gear(Material.NETHERITE_PICKAXE, "efficiency:5", "unbreaking:3", "mending:1", "fortune:3"));
                l.add(gear(Material.NETHERITE_AXE, "sharpness:5", "efficiency:5", "unbreaking:3", "mending:1"));
                l.add(gear(Material.SHIELD, "unbreaking:3", "mending:1"));
                l.add(gear(Material.ELYTRA, "unbreaking:3", "mending:1"));
                l.add(item(Material.FIREWORK_ROCKET, 64));
                l.add(item(Material.ENCHANTED_GOLDEN_APPLE, 8));
                l.add(item(Material.TOTEM_OF_UNDYING, 3));
                l.add(item(Material.ENDER_PEARL, 16));
                l.add(item(Material.EXPERIENCE_BOTTLE, 64));
                l.add(item(Material.GOLDEN_CARROT, 64));
                break;
            default:
                break;
        }
        return l;
    }

    private void handleKit(Player p, String[] a) {
        int lvl = level(p);
        if (a.length == 0 || a[0].equalsIgnoreCase("list")) {
            p.sendMessage(ChatColor.GOLD + "Киты:");
            for (String[] k : KITS) {
                int need = Integer.parseInt(k[2]);
                boolean ok = lvl >= need;
                p.sendMessage((ok ? ChatColor.GREEN : ChatColor.DARK_GRAY) + k[1] + ChatColor.GRAY
                        + " — /kit " + k[0] + (ok ? "" : " (нужен ранг " + RANKS[need - 1][1] + ")"));
            }
            return;
        }
        String q = String.join(" ", a).toLowerCase();
        String[] kit = null;
        for (String[] k : KITS) {
            if (k[0].equals(q) || k[1].toLowerCase().equals(q)) kit = k;
        }
        if (kit == null) {
            p.sendMessage(ChatColor.RED + "Такого кита нет. Список: /kit list");
            return;
        }
        int need = Integer.parseInt(kit[2]);
        if (lvl < need) {
            p.sendMessage(ChatColor.RED + "Нужен ранг: " + RANKS[need - 1][1] + " или выше.");
            return;
        }
        long minutes = Long.parseLong(kit[3]);
        String path = "kitcd." + p.getUniqueId() + "." + kit[0];
        long now = System.currentTimeMillis();
        if (lvl < RANKS.length) {
            long last;
            synchronized (this) {
                last = data.getLong(path, 0);
            }
            if (last > 0) {
                if (minutes < 0) {
                    p.sendMessage(ChatColor.RED + "Этот кит можно получить только один раз.");
                    return;
                }
                long left = minutes * 60_000L - (now - last);
                if (left > 0) {
                    p.sendMessage(ChatColor.RED + "Кит будет доступен через " + fmt(left) + ".");
                    return;
                }
            }
        }
        for (ItemStack it : kitItems(kit[0])) {
            Map<Integer, ItemStack> rest = p.getInventory().addItem(it);
            for (ItemStack r : rest.values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), r);
            }
        }
        if (lvl < RANKS.length) {
            synchronized (this) {
                data.set(path, now);
                save();
            }
        }
        p.sendMessage(ChatColor.GREEN + "Вы получили кит «" + kit[1] + "».");
    }

    private void handlePrefix(CommandSender s, String[] a) {
        if (a.length == 0 || a[0].equalsIgnoreCase("list")) {
            s.sendMessage(ChatColor.GOLD + "Префиксы (от слабого к сильному):");
            for (int i = 0; i < RANKS.length; i++) {
                s.sendMessage(color(getConfig().getString("ranks." + RANKS[i][0] + ".prefix", RANKS[i][2]))
                        + ChatColor.GRAY + "(" + RANKS[i][0] + ")");
            }
            return;
        }
        if (!s.hasPermission("guard.admin")) {
            s.sendMessage(ChatColor.RED + "Только для оператора.");
            return;
        }
        String mode = a[0].toLowerCase();
        if (mode.equals("set") && a.length >= 3) {
            int idx = findRank(a[2]);
            if (idx < 0) {
                s.sendMessage(ChatColor.RED + "Такого префикса нет. Смотрите /prefix list");
                return;
            }
            OfflinePlayer t = target(a[1]);
            synchronized (this) {
                data.set("ranks." + t.getUniqueId(), RANKS[idx][0]);
                save();
            }
            s.sendMessage(ChatColor.GREEN + a[1] + " теперь " + RANKS[idx][1] + ".");
        } else if (mode.equals("remove") && a.length >= 2) {
            OfflinePlayer t = target(a[1]);
            synchronized (this) {
                data.set("ranks." + t.getUniqueId(), null);
                save();
            }
            s.sendMessage(ChatColor.GREEN + "Префикс игрока " + a[1] + " сброшен.");
        } else {
            s.sendMessage("Используйте: /prefix set <ник> <ранг>, /prefix remove <ник>, /prefix list");
            return;
        }
        Player on = Bukkit.getPlayerExact(a[1]);
        if (on != null) enforceFly(on);
        updateBoards();
    }

    @SuppressWarnings("deprecation")
    private OfflinePlayer target(String name) {
        Player online = Bukkit.getPlayerExact(name);
        return online != null ? online : Bukkit.getOfflinePlayer(name);
    }

    private String joinFrom(String[] a, int from, String def) {
        if (a.length <= from) return def;
        return String.join(" ", Arrays.copyOfRange(a, from, a.length));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        switch (cmd.getName().toLowerCase()) {
            case "ban": {
                if (a.length < 1) return false;
                OfflinePlayer t = target(a[0]);
                doBan(t.getUniqueId(), a[0], 0, joinFrom(a, 1, "Нарушение правил"));
                sender.sendMessage(ChatColor.GREEN + a[0] + " забанен навсегда.");
                return true;
            }
            case "tempban": {
                if (!needLevel(sender, 6)) return true;
                if (a.length < 2) return false;
                long dur = parseDuration(a[1]);
                if (dur < 0) {
                    sender.sendMessage(ChatColor.RED + "Неверное время. Примеры: 30m, 12h, 5d, 2w");
                    return true;
                }
                OfflinePlayer t = target(a[0]);
                if (!canPunish(sender, t) || !durOk(sender, dur, true)) return true;
                doBan(t.getUniqueId(), a[0], dur, joinFrom(a, 2, "Нарушение правил"));
                sender.sendMessage(ChatColor.GREEN + a[0] + " забанен на " + (dur == 0 ? "навсегда" : fmt(dur)) + ".");
                return true;
            }
            case "unban": {
                if (a.length < 1) return false;
                OfflinePlayer t = target(a[0]);
                synchronized (this) {
                    boolean had = data.contains("bans." + t.getUniqueId());
                    data.set("bans." + t.getUniqueId(), null);
                    save();
                    sender.sendMessage(had ? ChatColor.GREEN + a[0] + " разбанен."
                            : ChatColor.YELLOW + a[0] + " не в бане.");
                }
                return true;
            }
            case "mute": {
                if (!needLevel(sender, 5)) return true;
                if (a.length < 2) return false;
                long dur = parseDuration(a[1]);
                if (dur < 0) {
                    sender.sendMessage(ChatColor.RED + "Неверное время. Примеры: 10m, 2h, 1d или perm");
                    return true;
                }
                OfflinePlayer t = target(a[0]);
                if (!canPunish(sender, t) || !durOk(sender, dur, false)) return true;
                doMute(t.getUniqueId(), a[0], dur, joinFrom(a, 2, "Нарушение правил чата"));
                sender.sendMessage(ChatColor.GREEN + a[0] + " в муте на " + (dur == 0 ? "навсегда" : fmt(dur)) + ".");
                return true;
            }
            case "unmute": {
                if (!needLevel(sender, 6)) return true;
                if (a.length < 1) return false;
                OfflinePlayer t = target(a[0]);
                synchronized (this) {
                    boolean had = data.contains("mutes." + t.getUniqueId());
                    data.set("mutes." + t.getUniqueId(), null);
                    save();
                    sender.sendMessage(had ? ChatColor.GREEN + "Мут с " + a[0] + " снят."
                            : ChatColor.YELLOW + a[0] + " не в муте.");
                }
                Player online = Bukkit.getPlayerExact(a[0]);
                if (online != null) online.sendMessage(ChatColor.GREEN + "Ваш мут снят.");
                return true;
            }
            case "setspawn": {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("Только для игроков.");
                    return true;
                }
                Player p = (Player) sender;
                setSpawn(p.getLocation());
                sender.sendMessage(ChatColor.GREEN + "Общий спавн установлен здесь.");
                return true;
            }
            case "spawn": {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("Только для игроков.");
                    return true;
                }
                Location spawn = getSpawn();
                if (spawn == null) {
                    sender.sendMessage(ChatColor.RED + "Спавн ещё не установлен.");
                    return true;
                }
                ((Player) sender).teleport(spawn);
                return true;
            }
            case "balance": {
                if (a.length >= 1 && sender.hasPermission("guard.admin")) {
                    OfflinePlayer t = target(a[0]);
                    sender.sendMessage(ChatColor.GREEN + a[0] + ": " + money(getBal(t.getUniqueId())));
                    return true;
                }
                if (!(sender instanceof Player)) {
                    sender.sendMessage("Только для игроков.");
                    return true;
                }
                sender.sendMessage(ChatColor.GREEN + "Ваш баланс: "
                        + money(getBal(((Player) sender).getUniqueId())));
                return true;
            }
            case "pay": {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("Только для игроков.");
                    return true;
                }
                if (a.length < 2) return false;
                Player from = (Player) sender;
                Player to = Bukkit.getPlayerExact(a[0]);
                if (to == null) {
                    sender.sendMessage(ChatColor.RED + "Игрок не в сети.");
                    return true;
                }
                if (to.equals(from)) {
                    sender.sendMessage(ChatColor.RED + "Нельзя платить самому себе.");
                    return true;
                }
                long amt = parseAmount(a[1]);
                if (amt <= 0) {
                    sender.sendMessage(ChatColor.RED + "Сумма должна быть целым числом больше нуля.");
                    return true;
                }
                if (getBal(from.getUniqueId()) < amt) {
                    sender.sendMessage(ChatColor.RED + "Недостаточно денег.");
                    return true;
                }
                setBal(from.getUniqueId(), getBal(from.getUniqueId()) - amt);
                setBal(to.getUniqueId(), getBal(to.getUniqueId()) + amt);
                from.sendMessage(ChatColor.GREEN + "Вы отправили " + money(amt) + " игроку " + to.getName());
                to.sendMessage(ChatColor.GREEN + from.getName() + " отправил вам " + money(amt));
                updateBoard(from);
                updateBoard(to);
                return true;
            }
            case "eco": {
                if (a.length < 3) return false;
                String mode = a[0].toLowerCase();
                long amt = parseAmount(a[2]);
                if (amt < 0) {
                    sender.sendMessage(ChatColor.RED + "Сумма должна быть целым неотрицательным числом.");
                    return true;
                }
                OfflinePlayer t = target(a[1]);
                UUID id = t.getUniqueId();
                long cur = getBal(id);
                if (mode.equals("give")) {
                    setBal(id, cur + amt);
                } else if (mode.equals("take")) {
                    setBal(id, cur - amt);
                } else if (mode.equals("set")) {
                    setBal(id, amt);
                } else {
                    return false;
                }
                sender.sendMessage(ChatColor.GREEN + a[1] + ": теперь " + money(getBal(id)));
                Player online = Bukkit.getPlayerExact(a[1]);
                if (online != null) updateBoard(online);
                return true;
            }
            case "fly": {
                Player p = playerOnly(sender);
                if (p == null || !needLevel(sender, 2)) return true;
                boolean on = !p.getAllowFlight();
                p.setAllowFlight(on);
                if (!on) p.setFlying(false);
                markExempt(p);
                p.sendMessage(on ? ChatColor.GREEN + "Полёт включён. Нажмите пробел дважды."
                        : ChatColor.YELLOW + "Полёт выключен.");
                return true;
            }
            case "feed": {
                Player p = playerOnly(sender);
                if (p == null || !needLevel(sender, 2)) return true;
                if (!cooldownOk(p, "feed", 5 * 60_000L)) return true;
                p.setFoodLevel(20);
                p.setSaturation(20f);
                p.sendMessage(ChatColor.GREEN + "Вы сыты.");
                return true;
            }
            case "workbench": {
                Player p = playerOnly(sender);
                if (p == null || !needLevel(sender, 2)) return true;
                p.openWorkbench(null, true);
                return true;
            }
            case "heal": {
                Player p = playerOnly(sender);
                if (p == null || !needLevel(sender, 3)) return true;
                if (!cooldownOk(p, "heal", 10 * 60_000L)) return true;
                healFull(p);
                p.sendMessage(ChatColor.GREEN + "Вы вылечены.");
                return true;
            }
            case "enderchest": {
                Player p = playerOnly(sender);
                if (p == null || !needLevel(sender, 3)) return true;
                p.openInventory(p.getEnderChest());
                return true;
            }
            case "kit": {
                Player p = playerOnly(sender);
                if (p == null) return true;
                handleKit(p, a);
                return true;
            }
            case "prefix": {
                handlePrefix(sender, a);
                return true;
            }
            default:
                return false;
        }
    }
}
