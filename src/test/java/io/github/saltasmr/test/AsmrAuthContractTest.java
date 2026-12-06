package io.github.saltasmr.test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrAuth;
import io.github.saltasmr.asmr.AsmrException;
import io.github.saltasmr.asmr.AsmrJson;
import io.github.saltasmr.asmr.AsmrUser;

/**
 * 账号密码登录离线契约测试：用 {@code com.sun.net.httpserver} 模拟 ASMR.ONE
 * {@code POST/GET /auth/me}，验证请求结构、token 应用、错误码映射、密码不泄漏。
 *
 * <p>不访问真实网络，也不需要真实账号。</p>
 */
public final class AsmrAuthContractTest {

    private static final String OK_PASSWORD = "p@ss\"w0rd\\line\n中文";
    private static final String TOKEN = "test-token-abcdef123456";
    private static final String SUCCESS_RESPONSE = "{\"user\":{\"loggedIn\":true,"
            + "\"name\":\"user-ok\",\"group\":\"supporter\",\"email\":\"u@example.com\","
            + "\"recommenderUuid\":\"uuid-1\"},\"token\":\"" + TOKEN + "\"}";

    private static final AtomicInteger requestCount = new AtomicInteger();
    private static final AtomicReference<String> lastMethod = new AtomicReference<>();
    private static final AtomicReference<String> lastPath = new AtomicReference<>();
    private static final AtomicReference<String> lastContentType = new AtomicReference<>();
    private static final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private static final AtomicReference<String> lastUserAgent = new AtomicReference<>();
    private static final AtomicReference<String> lastAccept = new AtomicReference<>();
    private static final AtomicReference<String> lastBody = new AtomicReference<>();

    private static String apiBase;

    public static void main(String[] args) throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", AsmrAuthContractTest::handle);
        server.setExecutor(executor);
        server.start();
        apiBase = "http://127.0.0.1:" + server.getAddress().getPort() + "/api";
        try {
            testSuccessfulLogin();
            testRequestShape();
            testWrongPassword401();
            testForbidden403();
            testServerError500();
            testNonJsonResponse();
            testMissingToken();
            testEchoedPasswordIsRedacted();
            testBlankCredentials();
            testFetchMe();
            testLogout();
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
        AsmrTestSupport.finish("AsmrAuthContractTest");
    }

    // ------------------------------------------------------------------
    // fixture
    // ------------------------------------------------------------------

    private static void handle(HttpExchange exchange) throws IOException {
        String body = readAll(exchange.getRequestBody());
        lastMethod.set(exchange.getRequestMethod());
        lastPath.set(exchange.getRequestURI().getPath());
        lastContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
        lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        lastUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
        lastAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
        lastBody.set(body);
        requestCount.incrementAndGet();
        boolean post = "POST".equals(exchange.getRequestMethod());
        try {
            if (!"/api/auth/me".equals(lastPath.get())) {
                send(exchange, 404, "{\"error\":\"unknown endpoint\"}");
                return;
            }
            if (!post) {
                // GET /auth/me：只有成功登录携带的正确 token 才返回用户。
                if (("Bearer " + TOKEN).equals(lastAuthorization.get())) {
                    send(exchange, 200, "{\"user\":{\"loggedIn\":true,\"name\":\"user-ok\","
                            + "\"group\":\"supporter\",\"email\":\"u@example.com\","
                            + "\"recommenderUuid\":\"uuid-1\"}}");
                } else {
                    sendEmpty(exchange, 401);
                }
                return;
            }
            String name = "";
            String password = "";
            try {
                Map<String, Object> root = AsmrJson.object(AsmrJson.parse(body.getBytes(StandardCharsets.UTF_8)));
                if (root != null) {
                    name = AsmrJson.string(root.get("name")) == null ? "" : AsmrJson.string(root.get("name"));
                    password = AsmrJson.string(root.get("password")) == null
                            ? "" : AsmrJson.string(root.get("password"));
                }
            } catch (IOException ignored) {
                send(exchange, 400, "{\"error\":\"invalid json\"}");
                return;
            }
            switch (name) {
                case "user-ok" -> {
                    if (OK_PASSWORD.equals(password)) {
                        send(exchange, 200, SUCCESS_RESPONSE);
                    } else {
                        send(exchange, 401, "{\"error\":\"invalid credentials\"}");
                    }
                }
                case "user-401" -> sendEmpty(exchange, 401);
                case "user-403" -> send(exchange, 403, "{\"error\":\"forbidden\"}");
                case "user-500" -> send(exchange, 500, "{\"error\":\"backend down\"}");
                case "user-badjson" -> sendRaw(exchange, 200, "<html>not json</html>");
                case "user-notoken" -> send(exchange, 200,
                        "{\"user\":{\"loggedIn\":true,\"name\":\"user-notoken\"}}");
                case "user-echo" -> send(exchange, 401,
                        "{\"error\":\"invalid credentials for password=" + password + "\"}");
                default -> send(exchange, 418, "{\"error\":\"unexpected user\"}");
            }
        } finally {
            exchange.close();
        }
    }

    private static String readAll(InputStream input) throws IOException {
        try (InputStream in = input) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendRaw(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    private static AsmrApi newApi() {
        return new AsmrApi(apiBase, null, false, 5000);
    }

    // ------------------------------------------------------------------
    // tests
    // ------------------------------------------------------------------

    private static void testSuccessfulLogin() {
        AsmrTestSupport.section("登录成功");
        try (AsmrApi api = newApi()) {
            AsmrAuth auth = api.login("user-ok", OK_PASSWORD);
            AsmrTestSupport.check(auth != null, "login 返回 AsmrAuth");
            AsmrTestSupport.checkEquals(TOKEN, auth.token(), "返回原始 token");
            AsmrTestSupport.check(auth.hasToken(), "hasToken 为 true");
            AsmrUser user = auth.user();
            AsmrTestSupport.checkEquals(true, user.loggedIn(), "user.loggedIn");
            AsmrTestSupport.checkEquals("user-ok", user.name(), "user.name");
            AsmrTestSupport.checkEquals("supporter", user.group(), "user.group");
            AsmrTestSupport.checkEquals("u@example.com", user.email(), "user.email");
            AsmrTestSupport.checkEquals("uuid-1", user.recommenderUuid(), "user.recommenderUuid");
            AsmrTestSupport.check(api.hasToken(), "login 成功后 AsmrApi 自动应用 token");
            String masked = api.getToken();
            AsmrTestSupport.check(masked != null && !masked.contains(TOKEN), "getToken 返回脱敏值");
            AsmrTestSupport.checkContains(masked, "***", "getToken 以 *** 开头");
            AsmrTestSupport.checkContains(masked, "3456", "getToken 保留末 4 位");
            AsmrTestSupport.check(!TOKEN.equals(auth.maskedToken()), "AsmrAuth.maskedToken 不含完整 token");
        } catch (IOException e) {
            AsmrTestSupport.fail("登录成功路径失败", e.toString());
        }
    }

    private static void testRequestShape() {
        AsmrTestSupport.section("登录请求结构");
        AsmrTestSupport.checkEquals("POST", lastMethod.get(), "登录使用 POST");
        AsmrTestSupport.checkEquals("/api/auth/me", lastPath.get(), "登录路径 /api/auth/me");
        AsmrTestSupport.checkContains(lastContentType.get(), "application/json", "Content-Type 为 JSON");
        AsmrTestSupport.checkEquals(AsmrApi.USER_AGENT, lastUserAgent.get(), "User-Agent 为插件标识");
        AsmrTestSupport.checkContains(lastAccept.get(), "application/json", "Accept 为 JSON");
        String body = lastBody.get();
        try {
            Map<String, Object> root = AsmrJson.object(AsmrJson.parse(body.getBytes(StandardCharsets.UTF_8)));
            AsmrTestSupport.check(root != null, "请求体是合法 JSON");
            if (root != null) {
                AsmrTestSupport.checkEquals("user-ok", root.get("name"), "请求体 name 正确");
                AsmrTestSupport.checkEquals(OK_PASSWORD, root.get("password"),
                        "请求体 password 正确（引号/反斜杠/换行/中文均已转义）");
            }
        } catch (IOException e) {
            AsmrTestSupport.fail("请求体不是合法 JSON", e.toString());
        }
    }

    private static void testWrongPassword401() {
        AsmrTestSupport.section("错误密码 401");
        try (AsmrApi api = newApi()) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-401", "wrong-password-abc"), "401 抛 AsmrException");
            if (thrown instanceof AsmrException failure) {
                AsmrTestSupport.checkEquals(401, failure.statusCode(), "异常携带 401");
                AsmrTestSupport.checkContains(failure.getMessage(), "用户名或密码错误", "异常中文可读");
                AsmrTestSupport.check(!String.valueOf(failure.getMessage()).contains("wrong-password-abc"),
                        "异常消息不含密码");
                AsmrTestSupport.check(!String.valueOf(failure).contains("wrong-password-abc"),
                        "异常 toString 不含密码");
                AsmrTestSupport.check(failure.getCause() == null, "登录失败异常不保留原始 cause");
            }
            AsmrTestSupport.check(!api.hasToken(), "登录失败不会应用 token");
        }
    }

    private static void testForbidden403() {
        AsmrTestSupport.section("403 映射");
        try (AsmrApi api = newApi()) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-403", "wrong-password-xyz"), "403 抛 AsmrException");
            if (thrown instanceof AsmrException failure) {
                AsmrTestSupport.checkEquals(403, failure.statusCode(), "异常携带 403");
                AsmrTestSupport.checkContains(failure.getMessage(), "用户名或密码错误", "403 中文可读");
                AsmrTestSupport.check(!String.valueOf(failure).contains("wrong-password-xyz"),
                        "403 异常不含密码");
            }
        }
    }

    private static void testServerError500() {
        AsmrTestSupport.section("500 映射");
        try (AsmrApi api = newApi()) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-500", "wrong-password-500"), "500 抛 AsmrException");
            if (thrown instanceof AsmrException failure) {
                AsmrTestSupport.checkEquals(500, failure.statusCode(), "异常携带 500");
                AsmrTestSupport.checkContains(failure.getMessage(), "服务端错误", "500 中文可读");
                AsmrTestSupport.check(!String.valueOf(failure).contains("wrong-password-500"),
                        "500 异常不含密码");
            }
        }
    }

    private static void testNonJsonResponse() {
        AsmrTestSupport.section("非 JSON 响应");
        try (AsmrApi api = newApi()) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-badjson", "wrong-password-json"), "非 JSON 响应抛异常");
            if (thrown instanceof AsmrException failure) {
                AsmrTestSupport.checkContains(failure.getMessage(), "不是合法 JSON", "非 JSON 错误可读");
                AsmrTestSupport.check(!String.valueOf(failure).contains("wrong-password-json"),
                        "非 JSON 异常不含密码");
            }
        }
    }

    private static void testMissingToken() {
        AsmrTestSupport.section("响应缺少 token");
        try (AsmrApi api = newApi()) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-notoken", "wrong-password-notoken"), "缺 token 抛异常");
            if (thrown instanceof AsmrException failure) {
                AsmrTestSupport.checkContains(failure.getMessage(), "缺少 token", "缺 token 错误可读");
                AsmrTestSupport.check(!api.hasToken(), "缺 token 时不应用登录态");
            }
        }
    }

    private static void testEchoedPasswordIsRedacted() {
        AsmrTestSupport.section("服务端回显密码时仍脱敏");
        String secret = "echo-secret-123";
        try (AsmrApi api = newApi()) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-echo", secret), "401 回显密码抛 AsmrException");
            if (thrown instanceof AsmrException failure) {
                AsmrTestSupport.check(!String.valueOf(failure.getMessage()).contains(secret),
                        "异常消息不含回显密码");
                AsmrTestSupport.check(failure.detail() == null || !failure.detail().contains(secret),
                        "异常 detail 不含回显密码");
                AsmrTestSupport.check(failure.detail() == null || failure.detail().contains("***"),
                        "异常 detail 中密码被替换为 ***");
                AsmrTestSupport.check(failure.getCause() == null, "异常不保留原始 cause");
            }
        }
    }

    private static void testBlankCredentials() {
        AsmrTestSupport.section("空凭据本地拦截");
        int before = requestCount.get();
        try (AsmrApi api = newApi()) {
            Throwable blankName = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("   ", "whatever-pass"), "空用户名抛异常");
            if (blankName != null) {
                AsmrTestSupport.checkContains(blankName.getMessage(), "不能为空", "空用户名错误可读");
                AsmrTestSupport.check(!String.valueOf(blankName).contains("whatever-pass"),
                        "空用户名异常不含密码");
            }
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("user-ok", ""), "空密码抛异常");
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login(null, null), "null 凭据抛异常");
        }
        AsmrTestSupport.checkEquals(before, requestCount.get(), "空凭据不发网络请求");
    }

    private static void testFetchMe() {
        AsmrTestSupport.section("fetchMe 校验登录态");
        try (AsmrApi api = newApi()) {
            Throwable notLoggedIn = AsmrTestSupport.checkThrows(AsmrException.class,
                    api::fetchMe, "未登录 fetchMe 抛异常");
            if (notLoggedIn instanceof AsmrException failure) {
                AsmrTestSupport.checkEquals(401, failure.statusCode(), "未登录状态码 401");
                AsmrTestSupport.checkContains(failure.getMessage(), "尚未登录", "未登录提示可读");
            }
            api.login("user-ok", OK_PASSWORD);
            AsmrUser user = api.fetchMe();
            AsmrTestSupport.checkEquals("user-ok", user.name(), "fetchMe 返回当前用户");
            AsmrTestSupport.checkEquals("Bearer " + TOKEN, lastAuthorization.get(),
                    "GET /auth/me 携带 Bearer token");
        } catch (IOException e) {
            AsmrTestSupport.fail("fetchMe 成功路径失败", e.toString());
        }
        try (AsmrApi api = newApi()) {
            api.setToken("expired-token-xyz");
            Throwable invalid = AsmrTestSupport.checkThrows(AsmrException.class,
                    api::fetchMe, "失效 token fetchMe 抛异常");
            if (invalid instanceof AsmrException failure) {
                AsmrTestSupport.checkEquals(401, failure.statusCode(), "失效 token 状态码 401");
                AsmrTestSupport.checkContains(failure.getMessage(), "登录状态已失效", "失效提示可读");
            }
        }
    }

    private static void testLogout() throws IOException {
        AsmrTestSupport.section("logout 清除 token");
        try (AsmrApi api = newApi()) {
            api.login("user-ok", OK_PASSWORD);
            AsmrTestSupport.check(api.hasToken(), "登录后 hasToken");
            api.logout();
            AsmrTestSupport.check(!api.hasToken(), "logout 后 hasToken 为 false");
            AsmrTestSupport.check(api.getToken() == null, "logout 后 getToken 为 null");
            AsmrTestSupport.checkThrows(AsmrException.class, api::fetchMe, "logout 后 fetchMe 失败");
        }
    }
}
