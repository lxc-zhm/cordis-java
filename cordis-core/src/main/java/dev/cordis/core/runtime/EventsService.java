package dev.cordis.core.runtime;

import dev.cordis.core.effect.Disposable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 事件总线:发布/订阅消息用(挂在根上下文上)。
 *
 * <p>监听器也是一种“效应”:注册它的运行实例卸载时会被自动移除。
 * 派发遵循冒泡规则:在上下文 A 上注册的监听器,能收到 A 及其子上下文发出的事件。
 * 四种派发模式:{@link #emit 顺序派发}、{@link #parallel 并行派发}、
 * {@link #bail 短路派发}、{@link #waterfall 瀑布派发}。</p>
 */
public final class EventsService {

    /**
     * 监听器回调;瀑布派发(waterfall)时,参数数组的最后一个元素是“下一步”回调。
     */
    @FunctionalInterface
    public interface Listener {
        Object invoke(Object... args);
    }

    /**
     * 一条监听器登记:注册所在的上下文 + 回调。
     */
    static final class Hook {
        /** 注册监听器的上下文:冒泡匹配的锚点。 */
        final Context ctx;
        /** 回调本体。 */
        final Listener listener;
        /** 全局监听器:不受冒泡规则限制,任何上下文发出的事件都收。 */
        boolean global;

        Hook(Context ctx, Listener listener) {
            this.ctx = ctx;
            this.listener = listener;
        }
    }

    /** 所属根上下文:日志与根串行化都走它。 */
    private final Context root;
    /** 事件名 → 监听器登记列表(挂载顺序)。 */
    private final Map<String, List<Hook>> hooks = new HashMap<>();

    EventsService(Context root) {
        this.root = root;
    }

    /**
     * 注册事件监听器,归当前 fiber 所有(卸载时自动移除)。
     *
     * @return 一个可用来手动移除监听器的动作
     */
    public Disposable on(Context ctx, String name, Listener listener, boolean prepend) {
        ctx.fiber().assertActive();
        Hook hook = new Hook(ctx, listener);
        return ctx.fiber().effect(cb -> {
            List<Hook> list = hooks.computeIfAbsent(name, k -> new ArrayList<>());
            if (prepend) list.add(0, hook);
            else list.add(hook);
            return (Disposable) () -> list.remove(hook);
        }, "ctx.on(\"" + name + "\")");
    }

    public Disposable onGlobal(Context owner, String name, Listener listener) {
        Hook hook = new Hook(owner, listener);
        hook.global = true;
        return owner.effect(c -> {
            hooks.computeIfAbsent(name, k -> new ArrayList<>()).add(hook);
            return (Disposable) () -> hooks.get(name).remove(hook);
        }, "ctx.onGlobal(" + name + ")");
    }

    public Disposable once(Context owner, String name, Listener listener) {
        Disposable[] handle = new Disposable[1];
        handle[0] = on(owner, name, args -> {
            handle[0].dispose();
            return listener.invoke(args);
        }, false);
        return handle[0];
    }

    List<Listener> dispatch(Context thisArg, String name) {
        return root.atomic(() -> dispatchLocked(thisArg, name));
    }

    private List<Listener> dispatchLocked(Context thisArg, String name) {
        List<Hook> list = hooks.get(name);
        if (list == null || list.isEmpty()) return List.of();
        List<Listener> out = new ArrayList<>();
        for (Hook hook : List.copyOf(list)) {
            if ((name.equals("internal/update") || name.equals("internal/config")) && thisArg != null
                    && hook.ctx.fiber().runtime != null && hook.ctx.fiber() != thisArg.fiber()) continue;
            if (accepts(hook, thisArg)) out.add(hook.listener);
        }
        return out;
    }

    /**
     * 冒泡规则:监听器注册的上下文,是派发上下文本身或其祖先时才接收。
     */
    private static boolean accepts(Hook hook, Context dispatchCtx) {
        if (dispatchCtx == null || hook.global) return true;
        for (Context c = dispatchCtx; c != null; c = c.getParent()) {
            if (c == hook.ctx) return true;
        }
        return false;
    }

    /**
     * 顺序派发:逐个调用监听器,不关心返回值;监听器抛异常只记日志,不打断别人。
     */
    public void emit(Context thisArg, String name, Object... args) {
        for (Listener listener : dispatch(thisArg, name)) {
            try {
                Object result = listener.invoke(args);
                if (result instanceof java.util.concurrent.CompletionStage<?> stage)
                    stage.whenComplete((v, error) -> {
                        if (error != null) root.logger("cordis").error(error);
                    });
            } catch (Throwable t) {
                root.logger("cordis").error(t);
            }
        }
    }

    /**
     * 并行派发的阻塞包装:发起全部监听器并等待它们的异步结果,有人抛错不打断别人,
     * 最后把第一个错误抛出去——对应 TS 版“并行跑完、任一失败即失败”的语义。
     */
    public void parallel(Context thisArg, String name, Object... args) {
        dev.cordis.core.effect.Stages.join(parallelAsync(thisArg, name, args));
    }

    /**
     * 先发起全部监听器,再等待完成;有人失败也不打断其余,等齐所有结果。
     */
    public java.util.concurrent.CompletionStage<Void> parallelAsync(Context from, String name, Object... args) {
        List<java.util.concurrent.CompletableFuture<?>> tasks = new ArrayList<>();
        for (Listener listener : dispatch(from, name)) {
            try {
                Object result = listener.invoke(args);
                tasks.add(result instanceof java.util.concurrent.CompletionStage<?> stage
                        ? stage.toCompletableFuture() : java.util.concurrent.CompletableFuture.completedFuture(result));
            } catch (Throwable error) {
                tasks.add(java.util.concurrent.CompletableFuture.failedFuture(error));
            }
        }
        return java.util.concurrent.CompletableFuture.allOf(tasks.toArray(java.util.concurrent.CompletableFuture[]::new));
    }

    public java.util.concurrent.CompletionStage<Object> serialAsync(Context from, String name, Object... args) {
        java.util.concurrent.CompletionStage<Object> task = java.util.concurrent.CompletableFuture.completedFuture(null);
        for (Listener listener : dispatch(from, name))
            task = task.thenCompose(previous -> {
                if (isBailed(previous)) return java.util.concurrent.CompletableFuture.completedFuture(previous);
                try {
                    Object result = listener.invoke(args);
                    if (result instanceof java.util.concurrent.CompletionStage<?> stage)
                        return stage.thenApply(value -> (Object) value);
                    return java.util.concurrent.CompletableFuture.completedFuture(result);
                } catch (Throwable error) {
                    return java.util.concurrent.CompletableFuture.failedFuture(error);
                }
            });
        return task;
    }

    /**
     * 判断监听器返回值是否表示“到此为止”。
     */
    static boolean isBailed(Object value) {
        return value != null && !Boolean.FALSE.equals(value);
    }

    /**
     * 短路派发:依次调用监听器,遇到一个“到此为止”的返回值就停;返回该值或 null。
     */
    public Object bail(Context thisArg, String name, Object... args) {
        for (Listener listener : dispatch(thisArg, name)) {
            Object result = listener.invoke(args);
            if (isBailed(result)) return result;
        }
        return null;
    }

    /**
     * 瀑布派发(洋葱式):最后一个参数是“最里层”的默认行为;
     * 每个监听器都会额外收到一个 next,调用 next 才会继续走后面的流程,
     * 不调用就等于否决(可用于拦截)。
     */
    @SuppressWarnings("unchecked")
    public Object waterfall(Context thisArg, String name, Object... argsWithNext) {
        List<Listener> cbs = new ArrayList<>(dispatch(thisArg, name));
        Object[] args = Arrays.copyOf(argsWithNext, argsWithNext.length - 1);
        Supplier<Object> inner = () -> {
            Object last = argsWithNext[argsWithNext.length - 1];
            if (last instanceof Listener l) return l.invoke(args);
            if (last instanceof Supplier<?> s) return ((Supplier<Object>) s).get();
            return null;
        };
        return waterfallStep(new ArrayDeque<>(cbs), args, inner);
    }

    private Object waterfallStep(java.util.ArrayDeque<Listener> cbs, Object[] args, Supplier<Object> inner) {
        if (cbs.isEmpty()) return inner.get();
        Listener cb = cbs.poll();
        Object[] full = Arrays.copyOf(args, args.length + 1);
        full[args.length] = (Supplier<Object>) () -> waterfallStep(cbs, args, inner);
        return cb.invoke(full);
    }

    private static final class ArrayDeque<T> extends java.util.ArrayDeque<T> {
        ArrayDeque(java.util.Collection<? extends T> c) {
            super(c);
        }
    }
}
