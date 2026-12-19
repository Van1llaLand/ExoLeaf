package ru.moonlightproject.dev.exoleaf.profiler;

import java.util.Objects;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

public final class TickProfilerHooks implements TickProfilers {
    public static final TickProfilerHooks INSTANCE = new TickProfilerHooks();
    private volatile @Nullable Session active;

    private TickProfilerHooks() {
    }

    public static @Nullable Session active() {
        return INSTANCE.active;
    }

    @Override
    public synchronized Registration register(Plugin owner, TickProfiler profiler) {
        Objects.requireNonNull(profiler);
        if (!org.bukkit.Bukkit.isPrimaryThread()) throw new IllegalStateException("Start profiling on the server thread");
        if (!owner.isEnabled()) throw new IllegalStateException("Profiler owner is disabled");
        if (this.active != null) throw new IllegalStateException("A tick profiler is already active");
        Session session = new Session(owner, profiler);
        this.active = session;
        return session;
    }

    public synchronized void unregister(Plugin owner) {
        if (this.active != null && this.active.owner == owner) this.active = null;
    }

    public final class Session implements Registration {
        private final Plugin owner;
        private final TickProfiler profiler;

        private Session(Plugin owner, TickProfiler profiler) {
            this.owner = owner;
            this.profiler = profiler;
        }

        @Override
        public void close() {
            synchronized (TickProfilerHooks.this) {
                if (active == this) active = null;
            }
        }

        public long begin(TickKind kind, World world, int x, int y, int z, String key, int id, @Nullable UUID uuid) {
            try {
                this.profiler.onTickStart(kind, world, x, y, z, key, id, uuid);
            } catch (RuntimeException | LinkageError failure) {
                this.fail(failure);
            }
            return System.nanoTime();
        }

        public void end(TickKind kind, World world, int x, int y, int z, String key, int id,
                        @Nullable UUID uuid, long started) {
            if (active != this) return;
            try {
                this.profiler.onTickEnd(kind, world, x, y, z, key, id, uuid, System.nanoTime() - started);
            } catch (RuntimeException | LinkageError failure) {
                this.fail(failure);
            }
        }

        private void fail(Throwable failure) {
            this.close();
            this.owner.getLogger().log(Level.WARNING, "Disabled failing ExoLeaf tick profiler", failure);
        }
    }
}
