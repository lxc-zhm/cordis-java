package dev.cordis.core.effect;

import java.util.concurrent.CompletionStage;

/**
 * 异步清理:其完成属于所属 fiber 生命周期的一部分。
 */
@FunctionalInterface
public interface AsyncDisposable extends Disposable {
    CompletionStage<Void> disposeAsync();

    @Override
    default void dispose() {
        disposeAsync().toCompletableFuture().join();
    }
}
