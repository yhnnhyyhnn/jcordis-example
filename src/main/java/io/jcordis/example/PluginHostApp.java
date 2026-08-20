package io.jcordis.example;

import io.jcordis.core.context.Context;
import io.jcordis.example.http.PluginApiServer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * jcordis 插件宿主应用入口。
 *
 * <p>启动后同时提供：
 * <ol>
 *   <li>jcordis 运行时（Context + Loader + JarWatcher 插件目录监听，jar 变更自动热替换）；</li>
 *   <li>HTTP 插件管理 API（上传插件 jar 即热加载）。</li>
 * </ol>
 *
 * <p>用法：{@code java -jar jcordis-example.jar [--port=8080] [--plugins-dir=./plugins]}
 */
public final class PluginHostApp {

    private PluginHostApp() {}

    public static void main(String[] args) throws Exception {
        int port = 8080;
        Path pluginDir = Path.of("./plugins");
        for (String arg : args) {
            if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()));
            } else if (arg.startsWith("--plugins-dir=")) {
                pluginDir = Path.of(arg.substring("--plugins-dir=".length()));
            } else {
                throw new IllegalArgumentException("unknown argument: " + arg);
            }
        }

        Context root = Context.create();
        new io.jcordis.core.logger.ConsoleExporter(root);
        PluginManager manager = new PluginManager(root, pluginDir);
        manager.start();
        PluginApiServer server = new PluginApiServer(manager, port);
        try {
            server.start();
        } catch (IOException e) {
            manager.stop();
            root.logger("app").error("cannot start http server: " + e.getMessage());
            System.exit(1);
        }

        root.logger("app")
                .info("jcordis plugin host started on port " + server.port()
                        + ", plugin dir: " + manager.pluginDir());
        root.logger("app")
                .info("upload a plugin:  curl -X POST --data-binary @your-plugin.jar "
                        + "\"http://localhost:" + server.port() + "/api/plugins/upload?filename=your-plugin.jar\"");
        root.logger("app")
                .info("list plugins:     curl http://localhost:" + server.port() + "/api/plugins");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            manager.stop();
            root.logger("app").info("plugin host stopped");
        }));

        CountDownLatch latch = new CountDownLatch(1);
        latch.await();
    }
}
