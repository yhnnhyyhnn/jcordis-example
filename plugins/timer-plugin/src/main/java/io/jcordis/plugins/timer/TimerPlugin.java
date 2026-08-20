package io.jcordis.plugins.timer;

import io.jcordis.core.context.Context;
import io.jcordis.core.registry.Plugin;
import io.jcordis.core.timer.TimerService;
import io.jcordis.core.util.Disposable;
import java.util.Map;

/**
 * 使用宿主提供的 {@link TimerService} 周期打日志的插件。
 *
 * <p>用于验证热替换：替换 jar（或改 config 的 intervalMs/message）后，周期日志的
 * 内容/频率立即变化——新 ClassLoader + 新 fiber 的 timer 生效，旧 timer 被 fiber
 * 卸载自动取消（时间可组合性）。
 */
public final class TimerPlugin implements Plugin {

    @Override
    public Object apply(Context ctx, Object config) {
        long intervalMs = 2000;
        String message = "tick";
        if (config instanceof Map<?, ?> map) {
            if (map.get("intervalMs") instanceof Number n) {
                intervalMs = n.longValue();
            }
            if (map.get("message") instanceof String s) {
                message = s;
            }
        }
        TimerService timer = (TimerService) ctx.get("timer");
        ctx.logger("timer")
                .info("timer-plugin loaded (interval=" + intervalMs + "ms, message=\"" + message + "\")");
        String tickMessage = message;
        timer.interval(() -> ctx.logger("timer").info(tickMessage), intervalMs);
        return (Disposable) () -> ctx.logger("timer").info("timer-plugin unloaded (timer cancelled by fiber)");
    }
}
