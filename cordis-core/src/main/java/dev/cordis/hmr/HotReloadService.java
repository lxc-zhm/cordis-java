package dev.cordis.hmr;

import dev.cordis.core.*;
import dev.cordis.core.effect.*;
import dev.cordis.loader.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.time.Duration;

/**
 * 监听源码目录、防抖编辑、编译新一代,失败时原子回滚。
 */
public final class HotReloadService implements AutoCloseable {
    /** 配置加载器:重载事务(卸旧装新)在这里执行。 */
    private final ComponentLoader loader;
    /** 源码模块解析器:编译与新一代管理。 */
    private final JavaModuleResolver resolver;
    /** 文件系统监听服务。 */
    private final WatchService watcher;
    /** 监听的目录登记:WatchKey → 目录(新增子目录也会注册进来)。 */
    private final Map<WatchKey, Path> directories = new ConcurrentHashMap<>();
    /** 防抖窗口内累积的变更 .java 文件。 */
    private final Set<Path> changed = ConcurrentHashMap.newKeySet();
    /** 防抖调度线程(daemon,单线程)。 */
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cordis-hmr");
        t.setDaemon(true);
        return t;
    });
    /** 防抖间隔(毫秒)。 */
    private final long debounceMillis;
    /** 监听循环线程:阻塞在 WatchService 上。 */
    private final Thread thread;
    /** 登记在根上下文上的所有权效应:根卸载时停止监听。 */
    private final Disposable ownership;
    /** 当前挂起的防抖任务(新变更到来时重置)。 */
    private ScheduledFuture<?> scheduled;
    /** 已关闭。 */
    private volatile boolean closed;
    /** 声明为 external 的文件:变化时不热换,只发出 hmr/restart-required。 */
    private final Set<Path> externals;

    public HotReloadService(ComponentLoader loader, JavaModuleResolver resolver, Duration debounce) throws IOException {
        this(loader, resolver, debounce, Set.of());
    }

    public HotReloadService(ComponentLoader loader, JavaModuleResolver resolver, Duration debounce, Set<Path> externals) throws IOException {
        if (debounce.isNegative()) throw new IllegalArgumentException("Negative debounce");
        this.loader = loader;
        this.resolver = resolver;
        this.debounceMillis = debounce.toMillis();
        this.externals = externals.stream().map(p -> Path.of(java.net.URI.create(resolver.url(p)))).collect(java.util.stream.Collectors.toUnmodifiableSet());
        watcher = FileSystems.getDefault().newWatchService();
        registerTree(resolver.sourceRoot());
        ownership = loader.context().effect(c -> (Disposable) this::stop, "HMR watcher");
        thread = Thread.ofVirtual().name("cordis-hmr-watch").start(this::watch);
    }

    private void registerTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path dir : paths.filter(Files::isDirectory).toList())
                directories.put(dir.register(watcher,
                        StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE), dir);
        }
    }

    private void watch() {
        try {
            while (!closed) {
                WatchKey key = watcher.take();
                Path directory = directories.get(key);
                if (directory != null) for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        changed.add(resolver.sourceRoot());
                        schedule();
                        continue;
                    }
                    Path file = directory.resolve((Path) event.context()).toAbsolutePath().normalize();
                    if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(file))
                        registerTree(file);
                    if (file.toString().endsWith(".java")) {
                        changed.add(file);
                        schedule();
                    }
                }
                if (!key.reset()) directories.remove(key);
            }
        } catch (ClosedWatchServiceException ignored) {
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException error) {
            loader.context().logger("hmr").error(error);
        }
    }

    private synchronized void schedule() {
        if (closed) return;
        if (scheduled != null) scheduled.cancel(false);
        scheduled = executor.schedule(() -> {
            Set<Path> batch = Set.copyOf(changed);
            changed.removeAll(batch);
            if (batch.stream().anyMatch(externals::contains)) {
                loader.context().emit("hmr/restart-required", batch);
                return;
            }
            try {
                reloadNow();
            } catch (Throwable error) {
                loader.context().emit("hmr/error", error);
                loader.context().logger("hmr").error(error);
            }
        }, debounceMillis, TimeUnit.MILLISECONDS);
    }

    /** 一次换下来的旧插件备份:loader/id/旧插件/新候选,恢复与诊断用。 */
    private record Saved(ComponentLoader loader, String id, Plugin old, Plugin fresh) {
    }

    /**
     * 先编译并引入全部候选,排空所有旧实例,再安装候选。
     */
    public synchronized void reloadNow() throws Exception {
        if (closed) throw new IllegalStateException("HMR is closed");
        loader.transaction(() -> {
            reloadTransaction();
            return null;
        });
    }

    private void reloadTransaction() throws Exception {
        List<ComponentLoader.Lease> leases = new ArrayList<>();
        Set<ComponentLoader> acquired = new HashSet<>();
        acquired.add(loader);
        try {
            boolean discovered;
            do {
                discovered = false;
                for (ComponentLoader branch : loader.tree())
                    if (acquired.add(branch)) {
                        leases.add(branch.acquireOperations().toCompletableFuture().get());
                        discovered = true;
                    }
            } while (discovered);
            performReload();
        } finally {
            for (int i = leases.size() - 1; i >= 0; i--) leases.get(i).close();
        }
    }

    private void performReload() throws Exception {
        List<Saved> plans = new ArrayList<>();
        try (JavaModuleResolver.Transaction transaction = resolver.beginReload()) {
            Set<String> sources = resolver.urls();
            for (ComponentLoader branch : loader.tree())
                for (String id : branch.ids()) {
                    var m = branch.mounted(id);
                    if (m.fiber == null || m.entry.disabled) continue;
                    String url = m.entry.url.startsWith("file:") ? m.entry.url : resolver.url(resolver.sourceRoot().resolve(m.entry.url));
                    if (!sources.contains(url)) continue;
                    plans.add(new Saved(branch, id, m.plugin, resolver.resolve(url)));
                }
            try {
                for (Saved saved : plans) saved.loader.detachForReload(saved.id);
                for (Saved saved : plans) saved.loader.remount(saved.id, saved.fresh);
                transaction.commit();
                loader.context().emit("hmr/reload", List.copyOf(plans.stream().map(Saved::id).toList()));
            } catch (Throwable failure) {
                transaction.close();
                for (Saved saved : plans)
                    try {
                        saved.loader.detachForReload(saved.id);
                    } catch (Throwable error) {
                        if (failure != error) failure.addSuppressed(error);
                    }
                for (Saved saved : plans)
                    try {
                        saved.loader.remount(saved.id, saved.old);
                    } catch (Throwable error) {
                        if (failure != error) failure.addSuppressed(error);
                    }
                throw dev.cordis.core.effect.Stages.propagate(failure);
            }
        }
    }

    private void stop() {
        closed = true;
        try {
            watcher.close();
        } catch (IOException error) {
            loader.context().logger("hmr").error(error);
        }
        executor.shutdownNow();
    }

    @Override
    public synchronized void close() {
        stop();
        ownership.dispose();
    }
}
