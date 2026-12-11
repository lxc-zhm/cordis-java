package dev.cordis.example.plugins;

import dev.cordis.core.Plugin;
import dev.cordis.core.effect.Disposable;
import dev.cordis.core.runtime.Context;
import dev.cordis.example.domain.Commerce;
import dev.cordis.example.persistence.CommerceDatabase;

import java.io.*;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 打开租户的持久化数据库;卸载只释放文件锁,绝不抹掉业务历史。
 */
public final class DatabasePlugin implements Plugin {
    /**
     * 数据库插件配置。
     *
     * @param file     快照文件路径
     * @param tenantId 租户 id(写入快照,防串用)
     */
    public record Config(Path file, String tenantId) {
        public Config {
            Objects.requireNonNull(file);
            Commerce.requireText(tenantId, "tenant id");
        }
    }

    @Override
    public String name() {
        return "database";
    }

    @Override
    public Object apply(Context ctx, Object config) {
        Config settings = (Config) config;
        try {
            CommerceDatabase database = CommerceDatabase.open(settings.file(), settings.tenantId());
            ctx.effect(c -> (Disposable) () -> {
                try {
                    database.close();
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }, "tenant database session");

            ctx.provide("database", database);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return null;
    }
}
