package io.jcordis.plugins.event;

import io.jcordis.core.context.Context;
import io.jcordis.core.event.EventOptions;
import io.jcordis.core.registry.Plugin;
import io.jcordis.core.util.Disposable;

/**
 * 事件监听插件：监听 {@code hmr/reload} 事件（宿主在每次插件加载/热替换后发出），
 * 打日志观察其他插件的变化。
 *
 * <p>用于验证：跨插件事件系统——上传/替换其他插件时，本插件立即打印反应。
 */
public final class EventPlugin implements Plugin {

    @Override
    public Object apply(Context ctx, Object config) {
        ctx.logger("event").info("event-plugin loaded, listening for hmr/reload");
        Disposable listener = ctx.on(
                "hmr/reload",
                (thisArg, args) -> {
                    String name = args.length > 0 && args[0] != null ? String.valueOf(args[0]) : "?";
                    ctx.logger("event").info("heard hmr/reload: " + name);
                    return null;
                },
                EventOptions.of(false, true));
        return (Disposable) () -> {
            listener.dispose();
            ctx.logger("event").info("event-plugin unloaded");
        };
    }
}
