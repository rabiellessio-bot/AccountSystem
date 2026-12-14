package it.accountsystem;

import org.bukkit.ChatColor;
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
    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> failures = new HashMap<>();
    private final SecureRandom random = new SecureRandom();

    @Override public void onEnable() {
        try {
            Files.createDirectories(getDataFolder().toPath());
            Class.forName("org.sqlite.JDBC");
            db = DriverManager.getConnection("jdbc:sqlite:" + getDataFolder().toPath().resolve("accounts.db"));
            try (Statement s = db.createStatement()) {
                s.executeUpdate("CREATE TABLE IF NOT EXISTS accounts (name TEXT PRIMARY KEY COLLATE NOCASE, salt TEXT NOT NULL, hash TEXT NOT NULL)");
            }
        } catch (Exception e) {
            // Senza database il server resterebbe senza protezione: meglio spegnerlo.
            getLogger().severe("Database error: " + e.getMessage());
            getServer().shutdown();
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("AccountSystem enabled.");
    }

    @Override public void onDisable() {
        try { if (db != null && !db.isClosed()) db.close(); } catch (SQLException ignored) {}
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        authenticated.remove(p.getUniqueId());
        p.sendMessage(ChatColor.GOLD + "Benvenuto! Usa /register <password> <password> oppure /login <password>.");
        p.sendMessage(ChatColor.YELLOW + "Finché non accedi non puoi muoverti o interagire.");
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) { authenticated.remove(e.getPlayer().getUniqueId()); }

    // --- Blocchi per chi non ha ancora fatto l'accesso ---

    private void block(Entity who, Cancellable event) {
        if (who instanceof Player p && !authenticated.contains(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler public void onMove(PlayerMoveEvent e) {
        if (!authenticated.contains(e.getPlayer().getUniqueId()) && e.getTo() != null &&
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
            authenticated.remove(p.getUniqueId());
            p.kickPlayer("Hai effettuato il logout. Rientra per accedere di nuovo.");
            return true;
        }
        if (authenticated.contains(p.getUniqueId())) { p.sendMessage("Sei già autenticato."); return true; }

        if (c.equals("register")) {
            if (a.length != 2) { p.sendMessage("Uso: /register <password> <password>"); return true; }
            if (a[0].length() < 8 || !a[0].equals(a[1])) { p.sendMessage("Password minimo 8 caratteri e le due password devono coincidere."); return true; }
            try {
                if (accountExists(p.getName())) { p.sendMessage("Questo nome account esiste già. Usa /login <password>."); return true; }
                byte[] salt = new byte[16]; random.nextBytes(salt);
                try (PreparedStatement ps = db.prepareStatement("INSERT INTO accounts(name,salt,hash) VALUES(?,?,?)")) {
                    ps.setString(1, p.getName()); ps.setString(2, Base64.getEncoder().encodeToString(salt)); ps.setString(3, hash(a[0], salt)); ps.executeUpdate();
                }
                p.sendMessage("Account creato.");
                authenticate(p);
            } catch (Exception ex) { p.sendMessage("Errore database."); getLogger().warning(ex.toString()); }
            return true;
        }

        if (c.equals("login")) {
            if (a.length != 1) { p.sendMessage("Uso: /login <password>"); return true; }
            try (PreparedStatement ps = db.prepareStatement("SELECT salt,hash FROM accounts WHERE name=?")) {
                ps.setString(1, p.getName());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) { p.sendMessage("Account non registrato. Usa /register <password> <password>."); return true; }
                    byte[] salt = Base64.getDecoder().decode(rs.getString(1));
                    if (!MessageDigest.isEqual(hash(a[0], salt).getBytes(StandardCharsets.UTF_8), rs.getString(2).getBytes(StandardCharsets.UTF_8))) {
                        if (failures.merge(p.getUniqueId(), 1, Integer::sum) >= MAX_ATTEMPTS) {
                            failures.remove(p.getUniqueId());
                            p.kickPlayer("Troppi tentativi errati.");
                        } else p.sendMessage("Password errata.");
                        return true;
                    }
                }
                authenticate(p);
            } catch (Exception ex) { p.sendMessage("Errore database."); getLogger().warning(ex.toString()); }
            return true;
        }
        return false;
    }

    private void authenticate(Player p) {
        failures.remove(p.getUniqueId());
        authenticated.add(p.getUniqueId());
        p.sendMessage(ChatColor.GREEN + "Accesso effettuato! Buon divertimento.");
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
