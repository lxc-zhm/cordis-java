package dev.cordis.loader;

import dev.cordis.core.effect.Disposable;

import java.nio.file.*;
import java.io.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * 监听根配置与动态 include 的文件。YAML 非法时保留原树继续运行。
 */
public final class ConfigWatcher implements AutoCloseable {
    /** 根加载器:调和入口。 */
    private final ComponentLoader root;
    /** 文件系统监听服务。 */
    private final WatchService watch;
    /** 配置文件 → 负责它的加载器(根文件 + 动态 include)。 */
    private final Map<Path, ComponentLoader> files = new ConcurrentHashMap<>();
    /** 监听目录 → 该目录下已登记的文件(用于识别新增文件)。 */
    private final Map<WatchKey, Path> directories = new ConcurrentHashMap<>();
    /** 已注册监听的目录,防止重复 register。 */
    private final Set<Path> registered = ConcurrentHashMap.newKeySet();
    /** 文件 → 待执行的防抖任务(编辑风暴只调和一次)。 */
    private final Map<Path, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    /** 防抖调度线程(daemon)。 */
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cordis-config");
        t.setDaemon(true);
        return t;
    });
    /** 防抖间隔(毫秒)。 */
    private final long delay;
    /** 全局监听 loader/config-open:新 include 文件出现时自动登记。 */
    private final Disposable hook;
    /** 登记在根上下文上的所有权效应:根卸载时停止监听。 */
    private final Disposable ownership;
    /** 已关闭。 */
    private volatile boolean closed;

    public ConfigWatcher(ComponentLoader root, Path file, Duration debounce) throws IOException {
        if (debounce.isNegative()) throw new IllegalArgumentException("Negative debounce");
        this.root = root;
        delay = debounce.toMillis();
        watch = FileSystems.getDefault().newWatchService();
        register(file, root);
        for (ComponentLoader loader : root.tree()) {
            if (loader.context().fiber().attachment("configPath") instanceof Path included) register(included, loader);
        }
        hook = root.context().onGlobal("loader/config-open", args -> {
            register((Path) args[0], (ComponentLoader) args[1]);
            return null;
        });
        ownership = root.context().effect(c -> (Disposable) this::stop, "config watcher");
        Thread.ofVirtual().name("cordis-config-watch").start(this::run);
    }

    private void register(Path path, ComponentLoader loader) {
        try {
            Path file = path.toRealPath();
            files.put(file, loader);
            if (registered.add(file.getParent())) directories.put(file.getParent().register(watch,
                    StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE), file.getParent());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private void run() {
        try {
            while (!closed) {
                WatchKey key = watch.take();
                Path directory = directories.get(key);
                if (directory != null) for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        for (Path file : files.keySet()) schedule(file);
                        continue;
                    }
                    Path file = directory.resolve((Path) event.context()).toAbsolutePath().normalize();
                    if (files.containsKey(file)) schedule(file);
                }
                if (!key.reset()) directories.remove(key);
            }
        } catch (ClosedWatchServiceException ignored) {
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void schedule(Path file) {
        pending.compute(file, (path, old) -> {
            if (old != null) old.cancel(false);
            if (closed) return null;
            return worker.schedule(() -> {
                try {
                    ComponentLoader loader = files.get(file);
                    if (loader.context().fiber().uid == null) {
                        files.remove(file);
                        return;
                    }
                    loader.load(ConfigFile.read(file));
                    root.context().emit("loader/config-reloaded", file);
                } catch (Exception error) {
                    root.context().emit("loader/config-error", file, error);
                    root.context().logger("loader").error(error);
                }
            }, delay, TimeUnit.MILLISECONDS);
        });
    }

    private void stop() {
        closed = true;
        try {
            watch.close();
        } catch (IOException error) {
            root.context().logger("loader").error(error);
        }
        worker.shutdownNow();
        files.clear();
        pending.clear();
    }

    @Override
    public void close() {
        stop();
        hook.dispose();
        ownership.dispose();
    }
}
