package dev.cordis.core.effect;

import dev.cordis.core.runtime.Context;

import java.util.ArrayList;
import java.util.List;

/**
 * 效应回调(效果体):{@code ctx.effect(...)} 和插件 apply 里要执行的回调。
 *
 * <p>回调可以返回:</p>
 * <ul>
 *   <li>一个 {@link Disposable} —— 单阶段效应:返回“以后怎么撤销”;</li>
 *   <li>{@code null} —— 没有需要撤销的东西;</li>
 *   <li>CompletionStage 或 AsyncEffect —— 异步阶段与异步迭代;</li>
 *   <li>一组 Disposable(Iterable)—— 多阶段效应:每产生一个就登记一个;
 *       阶段之间是“检查点”,运行实例的目标视图变了可以在这里停下,只回滚已完成的部分。</li>
 * </ul>
 */
@FunctionalInterface
public interface EffectCallback {

    /**
     * 执行效应回调,返回“以后怎么撤销”。
     *
     * @param ctx 效应执行所在的上下文
     * @return Disposable、Iterable、CompletionStage、AsyncEffect,或 null
     */
    Object execute(Context ctx);

    /**
     * 只把同步返回值整理成撤销动作列表;异步返回值由 Fiber 的运行器处理。
     */
    static List<Disposable> flatten(Object result) {
        switch (result) {
            case null -> {
                return List.of();
            }
            case Disposable d -> {
                return List.of(d);
            }
            case Iterable<?> it -> {
                List<Disposable> out = new ArrayList<>();
                for (Object o : it) {
                    if (o == null) continue;
                    if (!(o instanceof Disposable d)) {
                        throw new IllegalArgumentException("Invalid effect: expected Disposable, got " + o.getClass());
                    }
                    out.add(d);
                }
                return out;
            }
            default -> {
            }
        }
        throw new IllegalArgumentException("Invalid effect: expected Disposable or Iterable<Disposable>, got " + result.getClass());
    }
}
