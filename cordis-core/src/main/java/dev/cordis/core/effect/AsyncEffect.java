package dev.cordis.core.effect;

import java.util.concurrent.CompletionStage;

/**
 * 惰性异步效应迭代器:返回 null 的一步即终止迭代。
 */
@FunctionalInterface
public interface AsyncEffect {
    CompletionStage<Step> next();

    /**
     * 最后一步也可以携带逆操作,与生成器的 return 一样。
     */
    record Step(Disposable inverse, boolean done) {
        public static Step yield(Disposable inverse) {
            return new Step(inverse, false);
        }

        public static Step end() {
            return new Step(null, true);
        }
    }
}
