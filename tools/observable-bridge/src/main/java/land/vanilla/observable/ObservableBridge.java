package land.vanilla.observable;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import ru.moonlightproject.dev.exoleaf.profiler.TickProfilers;

public final class ObservableBridge extends JavaPlugin implements Listener {
    private static final String PERMISSION = "observablebridge.profile";

    private final Map<UUID, Long> lastRequest = new HashMap<>();
    private TickProfilers profilers;
    private Session session;
    private BukkitTask finishTask;
    private boolean exporting;
    private int maxResultEntries;
    private int maxTrackedEntries;
    private boolean diagnosticsEnabled;

    private record Session(UUID owner, Measurements measurements, TickProfilers.Registration registration, int startTick) {}

    @Override
    public void onEnable() {
        this.saveDefaultConfig();
        this.maxResultEntries = this.getConfig().getInt("profiler.max-result-entries");
        this.maxTrackedEntries = this.getConfig().getInt("profiler.max-tracked-entries");
        this.diagnosticsEnabled = this.getConfig().getBoolean("diagnostics.enabled", false);
        if (this.maxResultEntries < 0 || this.maxTrackedEntries < 0) {
            this.getLogger().severe("Profiler entry limits cannot be negative.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        try {
            this.profilers = TickProfilers.find().orElse(null);
        } catch (LinkageError absent) {
            this.profilers = null;
        }
        if (this.profilers == null) {
            this.getLogger().warning("The ExoLeaf tick profiler API is required.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        Bukkit.getMessenger().registerOutgoingPluginChannel(this, ObservableWire.OUT);
        Bukkit.getMessenger().registerIncomingPluginChannel(this, ObservableWire.IN, this::onMessage);
        Bukkit.getPluginManager().registerEvents(this, this);
        this.diagnostic("Diagnostics enabled. Incoming channel: " + ObservableWire.IN
            + "; outgoing channel: " + ObservableWire.OUT + ".");
    }

    @Override
    public void onDisable() {
        this.cancel();
        Bukkit.getMessenger().unregisterIncomingPluginChannel(this);
        Bukkit.getMessenger().unregisterOutgoingPluginChannel(this);
        this.lastRequest.clear();
        this.exporting = false;
    }

    private void onMessage(String channel, Player player, byte[] payload) {
        this.diagnostic("Received plugin message on " + channel + " (" + payload.length + " bytes, thread "
            + Thread.currentThread().getName() + ").");
        if (!Bukkit.isPrimaryThread()) {
            if (payload.length <= 512) {
                byte[] copy = payload.clone();
                Bukkit.getScheduler().runTask(this, () -> this.onMessage(channel, player, copy));
            }
            return;
        }
        if (!player.isOnline()) {
            this.diagnostic("Ignored message from an offline player.");
            return;
        }
        this.diagnostic("Player lists outbound channel: "
            + player.getListeningPluginChannels().contains(ObservableWire.OUT));

        UUID owner = player.getUniqueId();
        long now = System.nanoTime();
        Long last = this.lastRequest.get(owner);
        if (last != null && now - last < 100_000_000L) {
            this.diagnostic("Dropped request by the per-player rate limit.");
            return;
        }
        this.lastRequest.put(owner, now);

        try {
            var request = ObservableWire.request(payload);
            boolean permitted = player.hasPermission(PERMISSION);
            this.diagnostic("Decoded " + (request.availability() ? "availability" : "profile")
                + " request; profile permission: " + permitted + ".");
            if (request.availability()) {
                this.send(player, ObservableWire.availability(permitted));
                this.diagnostic("Sent availability response; permitted: " + permitted + ".");
                return;
            }
            if (!permitted) {
                this.send(player, ObservableWire.availability(false));
                this.diagnostic("Sent permission-denied availability response.");
                return;
            }
            if (this.session != null || this.exporting) {
                player.sendMessage(net.kyori.adventure.text.Component.text("A profile is already running."));
                return;
            }

            Measurements measurements = new Measurements(this.maxResultEntries, this.maxTrackedEntries);
            try {
                this.session = new Session(owner, measurements, this.profilers.register(this, measurements), Bukkit.getCurrentTick());
            } catch (IllegalStateException busy) {
                player.sendMessage(net.kyori.adventure.text.Component.text("The tick profiler is in use."));
                return;
            }
            long durationMillis = request.seconds() * 1000L;
            try {
                this.send(player, ObservableWire.started(System.currentTimeMillis() + durationMillis));
                this.finishTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
                    long end = now + durationMillis * 1_000_000L;
                    if (System.nanoTime() - end >= 0) this.finish();
                }, 1L, 1L);
            } catch (IOException | RuntimeException failure) {
                this.cancel();
                throw failure;
            }
        } catch (IOException malformed) {
            this.diagnostic("Rejected malformed request (" + payload.length + " bytes): " + malformed.getMessage());
        }
    }

    private void finish() {
        Session completed = this.session;
        if (completed == null) return;
        this.cancel();
        int ticks = Math.max(1, Bukkit.getCurrentTick() - completed.startTick());
        Player owner = Bukkit.getPlayer(completed.owner());
        if (!this.allowed(owner)) return;
        try {
            this.send(owner, ObservableWire.signal("ProfilingCompleted"));
        } catch (IOException error) {
            this.getLogger().warning("Could not encode completion: " + error.getMessage());
        }

        this.exporting = true;
        // The next scheduler cycle puts a server-tick boundary between close and exporting.
        Bukkit.getScheduler().runTask(this, () -> Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                Measurements.Snapshot snapshot = completed.measurements().snapshot();
                if (snapshot.trackingTruncated()) {
                    this.getLogger().warning("Profiler reached max-tracked-entries; some entries were not tracked.");
                }
                if (snapshot.resultTruncated()) {
                    this.getLogger().info("Profiler report limited to max-result-entries; retaining highest cumulative tick times.");
                }
                List<byte[]> reply = ObservableWire.result(snapshot.rows(), ticks);
                Bukkit.getScheduler().runTask(this, () -> {
                    this.exporting = false;
                    Player recipient = Bukkit.getPlayer(completed.owner());
                    if (recipient == owner && this.allowed(recipient)) this.send(recipient, reply);
                });
            } catch (IOException | RuntimeException error) {
                this.getLogger().warning("Could not export Observable profile: " + error.getMessage());
                if (this.isEnabled()) Bukkit.getScheduler().runTask(this, () -> {
                    this.exporting = false;
                    if (this.allowed(owner)) {
                        try {
                            this.send(owner, ObservableWire.signal("ProfilerInactive"));
                        } catch (IOException ignored) {
                        }
                    }
                });
            }
        }));
    }

    private boolean allowed(Player player) {
        return player != null && player.isOnline() && player.hasPermission(PERMISSION);
    }

    private void diagnostic(String message) {
        if (this.diagnosticsEnabled) this.getLogger().info("[diagnostics] " + message);
    }

    private void send(Player player, List<byte[]> packets) {
        for (byte[] packet : packets) player.sendPluginMessage(this, ObservableWire.OUT, packet);
    }

    private void cancel() {
        if (this.finishTask != null) this.finishTask.cancel();
        this.finishTask = null;
        if (this.session != null) this.session.registration().close();
        this.session = null;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID owner = event.getPlayer().getUniqueId();
        this.lastRequest.remove(owner);
        if (this.session != null && this.session.owner().equals(owner)) this.cancel();
    }
}
