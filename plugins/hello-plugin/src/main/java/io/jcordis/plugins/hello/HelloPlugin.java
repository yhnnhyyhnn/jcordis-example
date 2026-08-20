package io.jcordis.plugins.hello;

import io.jcordis.core.context.Context;
import io.jcordis.core.registry.Plugin;
import io.jcordis.core.util.Disposable;
import java.util.Map;

/**
 * 最简单的 jcordis 插件：加载/卸载打日志，读取 entry config 定制问候语。
 *
 * <p>用于验证：上传即加载、卸载时 Disposable 回调、config 变更触发 fiber 重启。
 */
public final class HelloPlugin implements Plugin {

    @Override
    public Object apply(Context ctx, Object config) {
        String greeting = "hello";
        String who = "jcordis";
        if (config instanceof Map<?, ?> map) {
            if (map.get("greeting") instanceof String s) {
                greeting = s;
            }
            if (map.get("who") instanceof String s) {
                who = s;
            }
        }
        ctx.logger("hello")
                .info(greeting + ", " + who + "! (hello-plugin loaded, config=" + config + ")");
        return (Disposable) () -> ctx.logger("hello").info("hello-plugin unloaded");
    }
}
