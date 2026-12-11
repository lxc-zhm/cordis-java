package dev.cordis.core.runtime;

import dev.cordis.core.coeffect.ContextualService;
import dev.cordis.core.effect.*;

import java.time.Duration;
import java.util.concurrent.*;

/**
 * 定时器与限流回调都算调用方 fiber 的效应(经 ctx.get 取得视图后,每个定时器归调用者所有)。
 */
public final class TimerService implements ContextualService<TimerService> {
    /** 服务注册所在的(提供者)上下文;定时器效应都登记在调用方 fiber 上。 */
    private final Context context;
    /** 共享的单线程调度器(daemon),所有定时器都从它触发。 */
    private final ScheduledExecutorService scheduler;

    public TimerService(Context owner) {
        context = owner;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cordis-timer");
            t.setDaemon(true);
            return t;
        });
        owner.effect(c -> (Disposable) scheduler::shutdownNow, "timer scheduler");
        owner.provide("timer", this);
    }

    private TimerService(Context context, ScheduledExecutorService scheduler) {
        this.context = context;
        this.scheduler = scheduler;
    }

    @Override
    public TimerService inContext(Context caller) {
        return new TimerService(caller, scheduler);
    }

    public Disposable timeout(Runnable callback, Duration delay) {
        return schedule(callback, delay, false);
    }

    public Disposable interval(Runnable callback, Duration period) {
        if (period.isZero()) throw new IllegalArgumentException("Zero interval");
        return schedule(callback, period, true);
    }

    private Disposable schedule(Runnable callback, Duration duration, boolean repeat) {
        if (duration.isNegative()) throw new IllegalArgumentException("Negative duration");
        return context.atomic(() -> {
            Disposable[] handle = new Disposable[1];
            handle[0] = context.effect(c -> {
                Runnable guarded = () -> context.atomic(() -> {
                    try {
                        if (context.fiber().uid != null && context.fiber().state != FiberState.UNLOADING)
                            callback.run();
                    } catch (Throwable error) {
                        context.logger("timer").error(error);
                    } finally {
                        if (!repeat) handle[0].dispose();
                    }
                    return null;
                });
                ScheduledFuture<?> future = repeat ? scheduler.scheduleAtFixedRate(guarded, duration.toNanos(), duration.toNanos(), TimeUnit.NANOSECONDS)
                        : scheduler.schedule(guarded, duration.toNanos(), TimeUnit.NANOSECONDS);
                return (Disposable) () -> future.cancel(false);
            }, repeat ? "interval" : "timeout");
            return handle[0];
        });
    }

    public final class ControlledCallback implements Runnable, AutoCloseable {
        /** 被包装的回调。 */
        private final Runnable callback;
        /** 防抖延迟/节流周期。 */
        private final Duration delay;
        /** true = 节流(周期内只执行第一次),false = 防抖(静默期后执行最后一次)。 */
        private final boolean throttle;
        /** 当前挂起的定时器句柄;防抖重置、节流占用时存在。 */
        private Disposable pending;
        /** 登记在调用方 fiber 上的所有权效应:fiber 卸载时自动取消挂起回调。 */
        private final Disposable ownership;
        /** 已关闭(手动 close 或所属 fiber 卸载)。 */
        private boolean closed;

        private ControlledCallback(Runnable callback, Duration delay, boolean throttle) {
            if (delay.isNegative()) throw new IllegalArgumentException("Negative duration");
            this.callback = callback;
            this.delay = delay;
            this.throttle = throttle;
            ownership = context.effect(c -> (Disposable) () -> {
                closed = true;
                if (pending != null) pending.dispose();
            }, throttle ? "throttle" : "debounce");
        }

        @Override
        public void run() {
            context.atomic(() -> {
                if (closed) return null;
                if (pending != null) {
                    if (throttle) return null;
                    pending.dispose();
                }
                pending = timeout(() -> {
                    pending = null;
                    callback.run();
                }, delay);
                return null;
            });
        }

        @Override
        public void close() {
            ownership.dispose();
        }
    }

    public ControlledCallback debounce(Runnable callback, Duration delay) {
        return new ControlledCallback(callback, delay, false);
    }

    /**
     * 后沿节流:每个周期只执行一次,以周期内的第一个请求为准。
     */
    public ControlledCallback throttle(Runnable callback, Duration delay) {
        return new ControlledCallback(callback, delay, true);
    }
}
