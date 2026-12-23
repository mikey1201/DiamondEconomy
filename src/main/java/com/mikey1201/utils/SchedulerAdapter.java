package com.mikey1201.utils;

import java.lang.reflect.Method;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Folia-safe scheduler adapter plus bounded asynchronous DB worker pools.
 *
 * Uses two bounded pools:
 * - {@code readPool} (4 daemon threads, queue 256): concurrent read queries
 *   ({@code /balance}, {@code /baltop}, {@code /eco log}, PlaceholderAPI refreshes,
 *   and player join sync).
 * - {@code mutationPool} (1 FIFO daemon thread, queue 256): strictly preserves
 *   submission order for asynchronous financial commands ({@code /eco give|take|set},
 *   {@code /pay}, {@code /paytoggle}, {@code /baltop toggle}) so back-to-back
 *   commands like {@code /eco set Steve 100} followed by {@code /eco give Steve 10}
 *   never execute out of order.
 *
 * Both pools drain cleanly in {@link #shutdownAndDrain(long)} before storage closes.
 */
public class SchedulerAdapter {

    private static final int READ_POOL_THREADS = 4;
    private static final int DB_QUEUE_CAPACITY = 256;

    private static final boolean IS_FOLIA = detectFolia();
    private static final Method GET_ASYNC_SCHEDULER = findMethod(Bukkit.class, "getAsyncScheduler");
    private static final Method GET_GLOBAL_SCHEDULER = findMethod(Bukkit.class, "getGlobalRegionScheduler");
    private static final Method ENTITY_GET_SCHEDULER = findMethod(Entity.class, "getScheduler");

    private static final Method ASYNC_RUN_NOW = findInterfaceMethod(
            "io.papermc.paper.threadedregions.scheduler.AsyncScheduler",
            "runNow", Plugin.class, Consumer.class);
    private static final Method ASYNC_RUN_AT_FIXED_RATE = findInterfaceMethod(
            "io.papermc.paper.threadedregions.scheduler.AsyncScheduler",
            "runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class, TimeUnit.class);
    private static final Method GLOBAL_RUN = findInterfaceMethod(
            "io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler",
            "run", Plugin.class, Consumer.class);
    private static final Method ENTITY_RUN = findInterfaceMethod(
            "io.papermc.paper.threadedregions.scheduler.EntityScheduler",
            "run", Plugin.class, Consumer.class, Runnable.class);
    private static final Method TASK_CANCEL = findInterfaceMethod(
            "io.papermc.paper.threadedregions.scheduler.ScheduledTask",
            "cancel");

    private final Plugin plugin;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final AtomicInteger inFlightDbTasks = new AtomicInteger(0);
    private final Object idleMonitor = new Object();
    private final ThreadPoolExecutor readPool;
    private final ThreadPoolExecutor mutationPool;

    public SchedulerAdapter(Plugin plugin) {
        this.plugin = plugin;
        AtomicInteger readSeq = new AtomicInteger(1);
        ThreadFactory readFactory = r -> {
            Thread t = new Thread(r, "DiamondEconomy-DB-Read-" + readSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        this.readPool = new ThreadPoolExecutor(
                READ_POOL_THREADS,
                READ_POOL_THREADS,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(DB_QUEUE_CAPACITY),
                readFactory,
                new ThreadPoolExecutor.AbortPolicy()
        );
        this.readPool.allowCoreThreadTimeOut(true);

        ThreadFactory mutFactory = r -> {
            Thread t = new Thread(r, "DiamondEconomy-DB-Mut-1");
            t.setDaemon(true);
            return t;
        };
        this.mutationPool = new ThreadPoolExecutor(
                1,
                1,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(DB_QUEUE_CAPACITY),
                mutFactory,
                new ThreadPoolExecutor.AbortPolicy()
        );
        this.mutationPool.allowCoreThreadTimeOut(true);

        if (IS_FOLIA && (GET_ASYNC_SCHEDULER == null || GET_GLOBAL_SCHEDULER == null
                || ENTITY_GET_SCHEDULER == null || ENTITY_RUN == null)) {
            Logger log = plugin.getLogger();
            log.severe("Folia detected, but expected scheduler reflection handles were unavailable.");
        }
    }

    private static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static Method findMethod(Class<?> clazz, String name, Class<?>... params) {
        if (!IS_FOLIA) {
            return null;
        }
        try {
            return clazz.getMethod(name, params);
        } catch (NoSuchMethodException | SecurityException e) {
            return null;
        }
    }

    private static Method findInterfaceMethod(String className, String name, Class<?>... params) {
        if (!IS_FOLIA) {
            return null;
        }
        try {
            return Class.forName(className).getMethod(name, params);
        } catch (ClassNotFoundException | NoSuchMethodException | SecurityException e) {
            return null;
        }
    }

    public boolean isActive() {
        return active.get();
    }

    /**
     * Submits a concurrent read/background database task to the bounded read pool.
     */
    public boolean submitDbTask(Runnable task) {
        return submitToPool(readPool, task);
    }

    /**
     * Submits a financial mutation command to the bounded FIFO mutation lane so
     * submission order is strictly preserved across back-to-back commands.
     */
    public boolean submitMutationTask(Runnable task) {
        return submitToPool(mutationPool, task);
    }

    /**
     * Submits a read task asynchronously for players/console, or inline for
     * {@link RemoteConsoleCommandSender} (RCON requires synchronous replies).
     */
    public boolean submitDbTaskForSender(CommandSender sender, Runnable task) {
        if (sender instanceof RemoteConsoleCommandSender) {
            if (!active.get()) {
                return false;
            }
            task.run();
            return true;
        }
        return submitDbTask(task);
    }

    /**
     * Submits a FIFO-ordered mutation task asynchronously for players/console,
     * or inline for {@link RemoteConsoleCommandSender} (RCON requires synchronous replies).
     */
    public boolean submitMutationTaskForSender(CommandSender sender, Runnable task) {
        if (sender instanceof RemoteConsoleCommandSender) {
            if (!active.get()) {
                return false;
            }
            task.run();
            return true;
        }
        return submitMutationTask(task);
    }

    private boolean submitToPool(ThreadPoolExecutor pool, Runnable task) {
        if (!active.get()) {
            return false;
        }
        inFlightDbTasks.incrementAndGet();
        try {
            pool.execute(() -> {
                try {
                    task.run();
                } finally {
                    if (inFlightDbTasks.decrementAndGet() == 0) {
                        synchronized (idleMonitor) {
                            idleMonitor.notifyAll();
                        }
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException rejected) {
            if (inFlightDbTasks.decrementAndGet() == 0) {
                synchronized (idleMonitor) {
                    idleMonitor.notifyAll();
                }
            }
            return false;
        }
    }

    /**
     * Executor view of the bounded read pool (throws {@link RejectedExecutionException}
     * when full or shutting down so callers can release deduplication keys cleanly).
     */
    public Executor dbExecutor() {
        return task -> {
            if (!submitDbTask(task)) {
                throw new RejectedExecutionException("DiamondEconomy DB executor is full or shutting down.");
            }
        };
    }

    /**
     * Blocks until all submitted DB read and mutation tasks have finished or the timeout expires.
     */
    public boolean awaitDbIdle(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        synchronized (idleMonitor) {
            while (inFlightDbTasks.get() > 0) {
                long remainingNs = deadline - System.nanoTime();
                if (remainingNs <= 0L) {
                    return false;
                }
                long ms = remainingNs / 1_000_000L;
                int ns = (int) (remainingNs % 1_000_000L);
                try {
                    idleMonitor.wait(ms, ns);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Marks this enable-cycle inactive and drains in-flight DB tasks across both
     * pools before storage connections are closed.
     */
    public void shutdownAndDrain(long timeoutMs) {
        active.set(false);
        mutationPool.shutdown();
        readPool.shutdown();
        long half = Math.max(100L, timeoutMs / 2L);
        try {
            if (!mutationPool.awaitTermination(half, TimeUnit.MILLISECONDS)) {
                mutationPool.shutdownNow();
            }
            if (!readPool.awaitTermination(half, TimeUnit.MILLISECONDS)) {
                readPool.shutdownNow();
            }
        } catch (InterruptedException e) {
            mutationPool.shutdownNow();
            readPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void runAsync(Runnable task) {
        if (IS_FOLIA) {
            try {
                Object asyncScheduler = GET_ASYNC_SCHEDULER.invoke(null);
                Consumer<Object> consumer = scheduledTask -> task.run();
                ASYNC_RUN_NOW.invoke(asyncScheduler, plugin, consumer);
                return;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to schedule async task on Folia", e);
            }
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
    }

    public Runnable runAsyncRepeating(Runnable task, long initialDelaySeconds, long periodSeconds) {
        long safeInitial = Math.max(1L, initialDelaySeconds);
        long safePeriod = Math.max(1L, periodSeconds);
        if (IS_FOLIA) {
            try {
                Object asyncScheduler = GET_ASYNC_SCHEDULER.invoke(null);
                Consumer<Object> consumer = scheduledTask -> task.run();
                Object handle = ASYNC_RUN_AT_FIXED_RATE.invoke(
                        asyncScheduler, plugin, consumer, safeInitial, safePeriod, TimeUnit.SECONDS);
                return () -> {
                    try {
                        TASK_CANCEL.invoke(handle);
                    } catch (ReflectiveOperationException ignored) {
                    }
                };
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to schedule repeating async task on Folia", e);
            }
        }
        BukkitTask handle = Bukkit.getScheduler().runTaskTimerAsynchronously(
                plugin, task, safeInitial * 20L, safePeriod * 20L);
        return handle::cancel;
    }

    public void runGlobal(Runnable task) {
        if (IS_FOLIA) {
            try {
                Object globalScheduler = GET_GLOBAL_SCHEDULER.invoke(null);
                Consumer<Object> consumer = scheduledTask -> task.run();
                GLOBAL_RUN.invoke(globalScheduler, plugin, consumer);
                return;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to schedule global region task on Folia", e);
            }
        }
        Bukkit.getScheduler().runTask(plugin, task);
    }

    public void runOnEntity(Entity entity, Runnable task) {
        runOnEntity(entity, task, null);
    }

    /**
     * Runs {@code task} on the entity's owning region/main thread, invoking
     * {@code onRetired} if the entity disconnects or retires before execution.
     */
    public void runOnEntity(Entity entity, Runnable task, Runnable onRetired) {
        if (entity == null) {
            if (onRetired != null) {
                onRetired.run();
            }
            return;
        }
        if (IS_FOLIA) {
            try {
                Object entityScheduler = ENTITY_GET_SCHEDULER.invoke(entity);
                Consumer<Object> consumer = scheduledTask -> task.run();
                Object scheduled = ENTITY_RUN.invoke(entityScheduler, plugin, consumer, onRetired);
                if (scheduled == null && onRetired != null) {
                    onRetired.run();
                }
                return;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to schedule entity region task on Folia", e);
            }
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (entity instanceof Player p) {
                if (p.isOnline()) {
                    task.run();
                } else if (onRetired != null) {
                    onRetired.run();
                }
            } else if (entity.isValid()) {
                task.run();
            } else if (onRetired != null) {
                onRetired.run();
            }
        });
    }

    /**
     * Safely dispatches a command reply onto the sender's appropriate thread
     * (player's entity region on Folia, global/main thread for console, or inline for RCON).
     */
    public void sendOnSenderThread(CommandSender sender, Runnable action) {
        if (!active.get() || !plugin.isEnabled()) {
            return;
        }
        if (sender instanceof RemoteConsoleCommandSender) {
            action.run();
            return;
        }
        try {
            if (sender instanceof Player player) {
                runOnEntity(player, () -> {
                    if (player.isOnline() && active.get() && plugin.isEnabled()) {
                        action.run();
                    }
                }, null);
            } else {
                runGlobal(() -> {
                    if (active.get() && plugin.isEnabled()) {
                        action.run();
                    }
                });
            }
        } catch (RuntimeException ignored) {
            // Plugin disabled concurrently during callback dispatch
        }
    }
}
