package io.jcordis.example.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jcordis.example.PluginManager;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * JDK 内置 HttpServer 实现的插件管理 REST API（零第三方框架）。
 *
 * <ul>
 *   <li>GET /health —— 存活探针</li>
 *   <li>GET /api/plugins —— 插件列表</li>
 *   <li>POST /api/plugins/upload?filename=xxx.jar —— 上传插件 jar（octet-stream body）并热加载</li>
 *   <li>GET /api/plugins/{name} —— 单个插件状态</li>
 *   <li>DELETE /api/plugins/{name} —— 卸载插件并删除 jar</li>
 *   <li>POST /api/plugins/{name}/reload —— 从目录现有 jar 强制重载</li>
 * </ul>
 */
public final class PluginApiServer {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PluginManager manager;
    private final int port;
    private HttpServer server;

    public PluginApiServer(PluginManager manager, int port) {
        this.manager = manager;
        this.port = port;
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::dispatch);
        server.start();
    }

    public int port() {
        return server != null ? server.getAddress().getPort() : port;
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private void dispatch(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            List<String> segments = pathSegments(exchange);
            if (segments.isEmpty()) {
                if ("GET".equals(method)) {
                    sendText(exchange, 200, "jcordis plugin host\n\n" + "GET    /health\n"
                            + "GET    /api/plugins\n"
                            + "POST   /api/plugins/upload?filename=xxx.jar\n"
                            + "GET    /api/plugins/{name}\n"
                            + "DELETE /api/plugins/{name}\n"
                            + "POST   /api/plugins/{name}/reload\n");
                } else {
                    sendJson(exchange, 405, Map.of("error", "method not allowed"));
                }
                return;
            }
            if (segments.size() == 1 && "health".equals(segments.get(0))) {
                if (!"GET".equals(method)) {
                    sendJson(exchange, 405, Map.of("error", "method not allowed"));
                    return;
                }
                sendJson(exchange, 200, Map.of("status", "ok", "plugins", manager.list().size()));
                return;
            }
            if (!(segments.size() >= 2 && "api".equals(segments.get(0)) && "plugins".equals(segments.get(1)))) {
                sendJson(exchange, 404, Map.of("error", "not found: /" + String.join("/", segments)));
                return;
            }
            if (segments.size() == 2) {
                if (!"GET".equals(method)) {
                    sendJson(exchange, 405, Map.of("error", "method not allowed"));
                    return;
                }
                sendJson(exchange, 200, Map.of("plugins", manager.list()));
            } else if (segments.size() == 3) {
                if ("upload".equals(segments.get(2))) {
                    if (!"POST".equals(method)) {
                        sendJson(exchange, 405, Map.of("error", "method not allowed"));
                        return;
                    }
                    handleUpload(exchange);
                } else {
                    handlePlugin(exchange, method, segments.get(2));
                }
            } else if (segments.size() == 4 && "reload".equals(segments.get(3)) && "POST".equals(method)) {
                handleReload(exchange, segments.get(2));
            } else {
                sendJson(exchange, 404, Map.of("error", "not found"));
            }
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            manager.loader().ctx().logger("http").error("request failed: " + e);
            sendJson(exchange, 500, Map.of("error", "internal error: " + e.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private void handlePlugin(HttpExchange exchange, String method, String name) throws IOException {
        Map<String, Object> status = manager.status(name);
        if (status == null) {
            sendJson(exchange, 404, Map.of("error", "plugin not found: " + name));
            return;
        }
        switch (method) {
            case "GET" -> sendJson(exchange, 200, status);
            case "DELETE" -> {
                manager.unload(name);
                sendJson(exchange, 200, Map.of("ok", true, "name", name, "unloaded", true));
            }
            default -> sendJson(exchange, 405, Map.of("error", "method not allowed"));
        }
    }

    private void handleReload(HttpExchange exchange, String name) throws IOException {
        if (manager.reload(name)) {
            sendJson(exchange, 200, Map.of("ok", true, "name", name, "action", "reloaded"));
        } else {
            sendJson(exchange, 404, Map.of("error", "plugin jar not found: " + name));
        }
    }

    private void handleUpload(HttpExchange exchange) throws IOException {
        String filename = queryParam(exchange, "filename");
        if (filename == null) {
            throw new IllegalArgumentException("missing query parameter: filename");
        }
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) {
            throw new IllegalArgumentException("empty request body");
        }
        Object config = parseConfig(queryParam(exchange, "config"));
        PluginManager.UploadResult result = manager.upload(bytes, filename, config);
        sendJson(exchange, 200, Map.of(
                "ok", true,
                "name", result.name(),
                "action", result.existed() ? "replaced" : "loaded",
                "jar", result.jar().toString()));
    }

    private static Object parseConfig(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String decoded = URLDecoder.decode(raw, StandardCharsets.UTF_8);
        try {
            return JSON.readValue(decoded, Object.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid config JSON: " + e.getMessage(), e);
        }
    }

    private static List<String> pathSegments(HttpExchange exchange) {
        String path = exchange.getRequestURI().getRawPath();
        return java.util.Arrays.stream(path.split("/"))
                .filter(s -> !s.isBlank())
                .toList();
    }

    private static String queryParam(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx < 0) {
                continue;
            }
            String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
            if (k.equals(key)) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void sendJson(HttpExchange exchange, int code, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void sendText(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
