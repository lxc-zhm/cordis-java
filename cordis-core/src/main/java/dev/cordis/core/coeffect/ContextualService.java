package dev.cordis.core.coeffect;

import dev.cordis.core.runtime.Context;

/**
 * Java 版显式的"上下文可追踪服务"。视图委托给共享状态,
 * 但每次操作都按调用方解析拦截策略。纯接口服务可以直接用
 * {@link Service#bind},不必手写具体视图类。
 */
@FunctionalInterface
public interface ContextualService<T> {
    T inContext(Context context);
}
