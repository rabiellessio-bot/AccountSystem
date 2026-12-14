package it.accountsystem;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class AccountSystem extends JavaPlugin implements Listener {
    private static final int MAX_ATTEMPTS = 5;

    private Connection db;
    // Giocatore online -> account in uso. Chi non è in questa mappa non ha fatto l'accesso.
    private final Map<UUID, String> sessions = new ConcurrentHashMap<>();
    private NamespacedKey managed;
    private final Map<UUID, Integer> failures = new HashMap<>();
    private final SecureRandom random = new SecureRandom();

    @Override public void onEnable() {
        try {
            Files.createDirectories(getDataFolder().toPath());
            Class.forName("org.sqlite.JDBC");
            db = DriverManager.getConnection("jdbc:sqlite:" + getDataFolder().toPath().resolve("accounts.db"));
            try (Statement s = db.createStatement()) {
                s.executeUpdate("CREATE TABLE IF NOT EXISTS accounts (name TEXT PRIMARY KEY COLLATE NOCASE, salt TEXT NOT NULL, hash TEXT NOT NULL)");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS profiles (name TEXT PRIMARY KEY COLLATE NOCASE, data TEXT NOT NULL)");
            }
        } catch (Exception e) {
            // Senza database il server resterebbe senza protezione: meglio spegnerlo.
            getLogger().severe("Database error: " + e.getMessage());
            getServer().shutdown();
            return;
        }
        managed = new NamespacedKey(this, "managed");
        getServer().getPluginManager().registerEvents(this, this);
        // Salvataggio periodico, per perdere poco in caso di crash.
        getServer().getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                String account = sessions.get(p.getUniqueId());
                if (account != null) save(account, p);
            }
        }, 600L, 600L);
        getLogger().info("AccountSystem enabled.");
    }

    @Override public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) release(p);
        try { if (db != null && !db.isClosed()) db.close(); } catch (SQLException ignored) {}
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        sessions.remove(p.getUniqueId());
        p.sendMessage(ChatColor.GOLD + "Benvenuto! Usa /register <account> <password> <password> oppure /login <account> <password>.");
        p.sendMessage(ChatColor.YELLOW + "Finché non accedi non puoi muoverti o interagire.");
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) { release(e.getPlayer()); }

    // --- Blocchi per chi non ha ancora fatto l'accesso ---

    private void block(Entity who, Cancellable event) {
        if (who instanceof Player p && !sessions.containsKey(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler public void onMove(PlayerMoveEvent e) {
        if (!sessions.containsKey(e.getPlayer().getUniqueId()) && e.getTo() != null &&
            (e.getFrom().getBlockX() != e.getTo().getBlockX() || e.getFrom().getBlockY() != e.getTo().getBlockY() || e.getFrom().getBlockZ() != e.getTo().getBlockZ()))
            e.setTo(e.getFrom());
    }

    @EventHandler public void onCommandTyped(PlayerCommandPreprocessEvent e) {
        String first = e.getMessage().split(" ")[0].toLowerCase(Locale.ROOT);
        if (first.equals("/login") || first.equals("/register")) return;
        block(e.getPlayer(), e);
    }

    @EventHandler public void onChat(AsyncPlayerChatEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onInteract(PlayerInteractEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onInteractEntity(PlayerInteractEntityEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onInteractAtEntity(PlayerInteractAtEntityEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onDrop(PlayerDropItemEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onSwap(PlayerSwapHandItemsEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onPickup(EntityPickupItemEvent e) { block(e.getEntity(), e); }
    @EventHandler public void onBreak(BlockBreakEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onPlace(BlockPlaceEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onClick(InventoryClickEvent e) { block(e.getWhoClicked(), e); }
    @EventHandler public void onOpen(InventoryOpenEvent e) { block(e.getPlayer(), e); }
    @EventHandler public void onDamage(EntityDamageEvent e) {
        block(e.getEntity(), e);
        if (e instanceof EntityDamageByEntityEvent hit) block(hit.getDamager(), e);
    }

    // --- Comandi ---

    @Override public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player p)) { sender.sendMessage("Solo i giocatori possono usare questo comando."); return true; }
        String c = cmd.getName().toLowerCase(Locale.ROOT);

        if (c.equals("logout")) {
            p.kickPlayer("Hai effettuato il logout. Rientra per accedere di nuovo.");
            return true;
        }
        if (sessions.containsKey(p.getUniqueId())) { p.sendMessage("Sei già autenticato. Usa /logout per cambiare account."); return true; }

        boolean register = c.equals("register");
        if (!register && !c.equals("login")) return false;
        if (a.length != (register ? 3 : 2)) {
            p.sendMessage(register ? "Uso: /register <account> <password> <password>" : "Uso: /login <account> <password>");
            return true;
        }
        String account = a[0];
        try {
            // Un nome Minecraft che è anche un account può entrare solo in quello (protegge OP e admin).
            if (!account.equalsIgnoreCase(p.getName()) && accountExists(p.getName())) {
                p.sendMessage("Il nome " + p.getName() + " è riservato: puoi accedere solo all'account omonimo.");
                return true;
            }
            if (register) {
                if (!account.matches("[A-Za-z0-9_]{3,16}")) { p.sendMessage("Nome account: 3-16 lettere, numeri o _."); return true; }
                if (a[1].length() < 8 || !a[1].equals(a[2])) { p.sendMessage("Password minimo 8 caratteri e le due password devono coincidere."); return true; }
                if (accountExists(account)) { p.sendMessage("Questo account esiste già."); return true; }
                byte[] salt = new byte[16]; random.nextBytes(salt);
                try (PreparedStatement ps = db.prepareStatement("INSERT INTO accounts(name,salt,hash) VALUES(?,?,?)")) {
                    ps.setString(1, account); ps.setString(2, Base64.getEncoder().encodeToString(salt)); ps.setString(3, hash(a[1], salt)); ps.executeUpdate();
                }
                p.sendMessage("Account creato.");
            } else if (!checkPassword(p, account, a[1])) return true;
            enter(p, account);
        } catch (Exception ex) { p.sendMessage("Errore, accesso non riuscito."); getLogger().warning(ex.toString()); }
        return true;
    }

    private boolean checkPassword(Player p, String account, String password) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("SELECT salt,hash FROM accounts WHERE name=?")) {
            ps.setString(1, account);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) { p.sendMessage("Account non registrato. Usa /register <account> <password> <password>."); return false; }
                byte[] salt = Base64.getDecoder().decode(rs.getString(1));
                if (MessageDigest.isEqual(hash(password, salt).getBytes(StandardCharsets.UTF_8), rs.getString(2).getBytes(StandardCharsets.UTF_8))) return true;
            }
        }
        if (failures.merge(p.getUniqueId(), 1, Integer::sum) >= MAX_ATTEMPTS) {
            failures.remove(p.getUniqueId());
            p.kickPlayer("Troppi tentativi errati.");
        } else p.sendMessage("Password errata.");
        return false;
    }

    // --- Stato del giocatore legato all'account ---

    private void enter(Player p, String account) throws Exception {
        // Una sola sessione per account: prima si salva la vecchia, poi si carica.
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (account.equalsIgnoreCase(sessions.get(other.getUniqueId()))) {
                release(other);
                other.kickPlayer("Il tuo account è stato aperto da un'altra sessione.");
            }
        }
        String data = null;
        try (PreparedStatement ps = db.prepareStatement("SELECT data FROM profiles WHERE name=?")) {
            ps.setString(1, account);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) data = rs.getString(1); }
        }
        if (data != null) {
            YamlConfiguration y = new YamlConfiguration();
            y.loadFromString(data); // se fallisce, non tocchiamo il giocatore
            apply(p, y);
        } else if (p.getPersistentDataContainer().has(managed, PersistentDataType.BYTE)) {
            wipe(p); // account nuovo: niente copie di oggetti rimasti su questo nome
        }
        p.getPersistentDataContainer().set(managed, PersistentDataType.BYTE, (byte) 1);
        sessions.put(p.getUniqueId(), account);
        failures.remove(p.getUniqueId());
        save(account, p);
        p.sendMessage(ChatColor.GREEN + "Accesso effettuato all'account " + account + "!");
    }

    private void release(Player p) {
        if (!sessions.containsKey(p.getUniqueId())) return;
        p.closeInventory();
        p.leaveVehicle();
        String account = sessions.remove(p.getUniqueId());
        // Svuota il nome Minecraft solo se il salvataggio è riuscito.
        if (save(account, p)) wipe(p);
    }

    private boolean save(String account, Player p) {
        YamlConfiguration y = new YamlConfiguration();
        boolean dead = p.isDead();
        y.set("inventory", Arrays.asList(p.getInventory().getContents()));
        y.set("ender", Arrays.asList(p.getEnderChest().getContents()));
        y.set("effects", new ArrayList<>(p.getActivePotionEffects()));
        y.set("location", dead ? p.getWorld().getSpawnLocation() : p.getLocation());
        y.set("bed", p.getRespawnLocation());
        y.set("health", dead ? 20.0 : p.getHealth());
        y.set("food", dead ? 20 : p.getFoodLevel());
        y.set("saturation", (double) p.getSaturation());
        y.set("level", p.getLevel());
        y.set("exp", (double) p.getExp());
        y.set("gamemode", p.getGameMode().name());
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO profiles(name,data) VALUES(?,?) ON CONFLICT(name) DO UPDATE SET data=excluded.data")) {
            ps.setString(1, account); ps.setString(2, y.saveToString()); ps.executeUpdate();
            return true;
        } catch (Exception ex) { getLogger().warning("Impossibile salvare il profilo " + account + ": " + ex); return false; }
    }

    private void apply(Player p, YamlConfiguration y) {
        ItemStack[] inventory = y.getList("inventory").toArray(new ItemStack[0]);
        ItemStack[] ender = y.getList("ender").toArray(new ItemStack[0]);
        wipe(p);
        p.getInventory().setContents(inventory);
        p.getEnderChest().setContents(ender);
        for (Object effect : y.getList("effects")) p.addPotionEffect((PotionEffect) effect);
        p.setGameMode(GameMode.valueOf(y.getString("gamemode")));
        p.setHealth(Math.max(1, Math.min(p.getMaxHealth(), y.getDouble("health"))));
        p.setFoodLevel(y.getInt("food"));
        p.setSaturation((float) y.getDouble("saturation"));
        p.setLevel(y.getInt("level"));
        p.setExp((float) y.getDouble("exp"));
        p.setRespawnLocation(y.getLocation("bed"));
        Location location = y.getLocation("location");
        if (location != null) p.teleport(location);
    }

    private void wipe(Player p) {
        p.getInventory().clear();
        p.getEnderChest().clear();
        for (PotionEffect effect : p.getActivePotionEffects()) p.removePotionEffect(effect.getType());
        p.setLevel(0);
        p.setExp(0);
        p.setRespawnLocation(null);
    }

    private boolean accountExists(String n) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement("SELECT 1 FROM accounts WHERE name=?")) {
            ps.setString(1, n);
            try (ResultSet r = ps.executeQuery()) { return r.next(); }
        }
    }

    // PBKDF2-HMAC-SHA256: derivazione lenta della password, senza conservarla in chiaro.
    private String hash(String password, byte[] salt) throws Exception {
        var spec = new javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, 210000, 256);
        byte[] out = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        spec.clearPassword();
        return Base64.getEncoder().encodeToString(out);
    }
}
