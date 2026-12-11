package dev.cordis.loader;

import dev.cordis.core.runtime.*;
import dev.cordis.hmr.HotReloadService;

import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;

/**
 * 组合配置、可选源码 HMR 与核心服务的托管应用入口。
 */
public final class CordisApplication implements AutoCloseable {
    /** 应用根上下文。 */
    public final Context context;
    /** 配置树加载器(根文件 + group/include)。 */
    public final ComponentLoader loader;
    /** 源码模块解析器(编译 .java 目录)。 */
    private final JavaModuleResolver modules;
    /** 配置文件监听;未开 watch 时为 null。 */
    private final ConfigWatcher configs;
    /** 源码热更新服务;未开 watch 时为 null。 */
    private final HotReloadService hmr;
    /** 已关闭。 */
    private boolean closed;

    private CordisApplication(Context context, ComponentLoader loader, JavaModuleResolver modules, ConfigWatcher configs, HotReloadService hmr) {
        this.context = context;
        this.loader = loader;
        this.modules = modules;
        this.configs = configs;
        this.hmr = hmr;
    }

    public static CordisApplication open(Path config, Path sources, boolean watch) throws Exception {
        Context context = Context.createRoot();
        JavaModuleResolver modules = new JavaModuleResolver(sources);
        ComponentLoader loader = null;
        ConfigWatcher configs = null;
        HotReloadService hmr = null;
        try {
            new TimerService(context);
            loader = ConfigFile.open(context, modules, config);
            if (watch) {
                configs = new ConfigWatcher(loader, config, Duration.ofMillis(150));
                hmr = new HotReloadService(loader, modules, Duration.ofMillis(150));
            }
            return new CordisApplication(context, loader, modules, configs, hmr);
        } catch (Throwable error) {
            if (hmr != null) hmr.close();
            if (configs != null) configs.close();
            if (loader != null) loader.close();
            context.fiber().dispose();
            modules.close();
            throw error;
        }
    }

    @Override
    public synchronized void close() throws Exception {
        if (closed) return;
        closed = true;
        if (hmr != null) hmr.close();
        if (configs != null) configs.close();
        loader.close();
        context.fiber().dispose();
        modules.close();
    }

    /**
     * 用法:CordisApplication config.yaml 源码目录 [--watch]。
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3 || (args.length == 3 && !args[2].equals("--watch") && !args[2].equals("--check")))
            throw new IllegalArgumentException("Usage: CordisApplication <config.yaml> <source-directory> [--watch|--check]");
        CordisApplication app = open(Path.of(args[0]), Path.of(args[1]), args.length == 3 && args[2].equals("--watch"));
        if (args.length == 3 && args[2].equals("--check")) {
            try (app) {
                for (ComponentLoader branch : app.loader.tree())
                    dev.cordis.core.effect.Stages.join(branch.awaitAllAsync());
            }
            return;
        }
        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                app.close();
            } catch (Exception error) {
                error.printStackTrace();
            } finally {
                shutdown.countDown();
            }
        }, "cordis-shutdown"));
        shutdown.await();
    }
}
