package io.github.saltasmr.test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrWork;

/**
 * 离线代理契约测试：
 * <ol>
 *   <li>Windows 注册表 {@code reg query} 输出的纯函数解析（假输出，不碰真实注册表）；</li>
 *   <li>{@link AsmrApi#setProxyOverride(String)} 的参数校验与优先级；</li>
 *   <li>显式覆盖是否真的被用于 API 与 CDN 请求（用本地绝对地址代理 fixture 验证）。</li>
 * </ol>
 *
 * <p>运行：{@code java -cp "build\test-classes;build\classes" io.github.saltasmr.test.AsmrProxyContractTest}</p>
 */
public final class AsmrProxyContractTest {

    private static final String REG_HEADER =
            "HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings\r\n";

    private AsmrProxyContractTest() {
    }

    public static void main(String[] args) throws Exception {
        testRegistryParsing();
        testDetectSystemProxyHostPort();
        testOverrideValidation();
        testOverrideUsedForApiAndCdn();
        testNoOverrideMeansDirect();
        AsmrTestSupport.finish("AsmrProxyContractTest");
    }

    // ------------------------------------------------------------------
    // 0) detectSystemProxyHostPort()：真实注册表只读探测（环境相关，只校验约定）
    // ------------------------------------------------------------------

    private static void testDetectSystemProxyHostPort() {
        AsmrTestSupport.section("detectSystemProxyHostPort() 只读探测");
        String detected;
        try {
            detected = AsmrApi.detectSystemProxyHostPort();
            AsmrTestSupport.check(true, "调用不抛异常");
        } catch (RuntimeException e) {
            AsmrTestSupport.fail("调用不得抛未检查异常", e.toString());
            return;
        }
        AsmrTestSupport.info("detectSystemProxyHostPort() = " + detected
                + (detected == null ? "（本环境无系统代理，属约定内结果）" : ""));
        AsmrTestSupport.checkEquals(detected, AsmrApi.detectSystemProxyHostPort(),
                "60s 缓存内两次调用结果一致");
        if (detected != null) {
            AsmrTestSupport.check(detected.matches("(\\[[0-9A-Fa-f:.]+\\]|[^:]+):\\d{1,5}"),
                    "返回格式为 host:port（实际 " + detected + "）");
        }
    }

    // ------------------------------------------------------------------
    // 1) reg 输出解析（纯函数）
    // ------------------------------------------------------------------

    private static void testRegistryParsing() {
        AsmrTestSupport.section("Windows 注册表代理输出解析");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    127.0.0.1:7897\r\n",
                "https", "127.0.0.1", 7897, "ProxyEnable=0x1 + host:port（https）");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    127.0.0.1:7897\r\n",
                "http", "127.0.0.1", 7897, "ProxyEnable=0x1 + host:port（http）");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    http=127.0.0.1:7897;https=127.0.0.1:7898\r\n",
                "http", "127.0.0.1", 7897, "按 scheme 取 http 项");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    http=127.0.0.1:7897;https=127.0.0.1:7898\r\n",
                "https", "127.0.0.1", 7898, "按 scheme 取 https 项");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    https=127.0.0.1:7898\r\n",
                "http", "127.0.0.1", 7898, "缺 http 项时回退 https 项");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    http://127.0.0.1:7897\r\n",
                "https", "127.0.0.1", 7897, "ProxyServer 带协议前缀可解析");
        checkProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    1\r\n"
                        + "    ProxyServer    REG_SZ    [::1]:7897\r\n",
                "https", "::1", 7897, "IPv6 字面量代理可解析");
        checkNoProxy(null, "https", "null 输出");
        checkNoProxy("", "https", "空输出");
        checkNoProxy("HKEY_CURRENT_USER\\...\r\n", "https", "没有 ProxyEnable/ProxyServer");
        checkNoProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n",
                "https", "缺 ProxyServer");
        checkNoProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x0\r\n"
                        + "    ProxyServer    REG_SZ    127.0.0.1:7897\r\n",
                "https", "ProxyEnable=0x0 视为禁用");
        checkNoProxy(REG_HEADER
                        + "    ProxyServer    REG_SZ    127.0.0.1:7897\r\n",
                "https", "缺 ProxyEnable 视为禁用");
        checkNoProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ\r\n",
                "https", "ProxyServer 值为空");
        checkNoProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    socks=127.0.0.1:1080\r\n",
                "https", "只有 socks 项时不能当 HTTP 代理");
        checkNoProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    not-a-host-port\r\n",
                "https", "ProxyServer 地址非法");
        checkNoProxy(REG_HEADER
                        + "    ProxyEnable    REG_DWORD    0x1\r\n"
                        + "    ProxyServer    REG_SZ    127.0.0.1:70000\r\n",
                "https", "ProxyServer 端口越界");
    }

    private static void checkProxy(String output, String scheme, String host, int port, String what) {
        Proxy proxy = AsmrApi.parseWindowsProxyRegOutput(output, scheme);
        if (proxy == null) {
            AsmrTestSupport.fail(what, "解析结果为 null");
            return;
        }
        InetSocketAddress address = (InetSocketAddress) proxy.address();
        boolean ok = proxy.type() == Proxy.Type.HTTP
                && host.equals(address.getHostString())
                && port == address.getPort();
        if (ok) {
            AsmrTestSupport.pass(what + " -> " + host + ":" + port);
        } else {
            AsmrTestSupport.fail(what, "解析为 " + proxy.type() + " " + address.getHostString() + ":" + address.getPort());
        }
    }

    private static void checkNoProxy(String output, String scheme, String what) {
        Proxy proxy = AsmrApi.parseWindowsProxyRegOutput(output, scheme);
        if (proxy == null) {
            AsmrTestSupport.pass(what + " -> 直连");
        } else {
            AsmrTestSupport.fail(what, "期望 null，实际 " + proxy);
        }
    }

    // ------------------------------------------------------------------
    // 2) 覆盖参数校验
    // ------------------------------------------------------------------

    private static void testOverrideValidation() {
        AsmrTestSupport.section("setProxyOverride 参数校验与优先级");
        AsmrApi api = new AsmrApi("http://127.0.0.1:1/api", null, false, 1000);
        try {
            AsmrTestSupport.check(!api.hasProxyOverride(), "初始无覆盖");
            api.setProxyOverride("127.0.0.1:7897");
            AsmrTestSupport.check(api.hasProxyOverride(), "host:port 覆盖被接受");
            api.setProxyOverride("http://127.0.0.1:7898");
            AsmrTestSupport.check(api.hasProxyOverride(), "带协议前缀的覆盖被接受");
            api.setProxyOverride(null);
            AsmrTestSupport.check(!api.hasProxyOverride(), "null 取消覆盖");
            api.setProxyOverride("   ");
            AsmrTestSupport.check(!api.hasProxyOverride(), "空白取消覆盖");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.setProxyOverride("127.0.0.1"), "缺端口被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.setProxyOverride(":7897"), "缺主机被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.setProxyOverride("127.0.0.1:0"), "端口 0 被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.setProxyOverride("127.0.0.1:99999"), "端口越界被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.setProxyOverride("not a proxy"), "非 host:port 被拒绝");
            api.setProxyOverride("127.0.0.1:7897");
            api.close();
            AsmrTestSupport.check(!api.hasProxyOverride(), "close 清空覆盖");
        } finally {
            api.close();
        }
    }

    // ------------------------------------------------------------------
    // 3) 覆盖真的生效：API 与 CDN 请求都走代理
    // ------------------------------------------------------------------

    private static void testOverrideUsedForApiAndCdn() throws Exception {
        AsmrTestSupport.section("显式覆盖用于 API 与 CDN 请求");
        int unreachablePort = unusedPort();
        String fakeApiBase = "http://127.0.0.1:" + unreachablePort + "/api";
        ProxyFixture fixture = new ProxyFixture(2);
        Thread fixtureThread = new Thread(fixture, "asmr-proxy-fixture");
        fixtureThread.setDaemon(true);
        fixtureThread.start();
        AsmrApi api = new AsmrApi(fakeApiBase, null, false, 3000);
        try {
            api.setProxyOverride("127.0.0.1:" + fixture.port());
            AsmrPage<AsmrWork> page = api.works(1, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(1, page.items().size(), "API 请求经显式代理成功");
            AsmrTestSupport.checkEquals(777L, page.items().get(0).id(), "代理返回的作品被解析");
            String firstLine = fixture.requestLines.isEmpty() ? "" : fixture.requestLines.get(0);
            AsmrTestSupport.checkContains(String.valueOf(firstLine),
                    "http://127.0.0.1:" + unreachablePort + "/api/works", "HTTP 代理收到绝对形式请求行");

            // https 走代理需要 CONNECT 隧道，fixture 只验证 http 绝对形式；真实 https 代理路径
            // 由 AsmrApiLiveProbe 用系统代理实测覆盖。
            byte[] cdnBytes = api.fetchBytes("http://cdn.example.invalid/cover.jpg");
            AsmrTestSupport.check(cdnBytes.length > 0, "CDN（非 API host）请求同样经显式代理");
            AsmrTestSupport.check(fixture.await(5000), "代理 fixture 收到两次连接（实际 " + fixture.requestLines.size() + "）");
        } catch (IOException e) {
            AsmrTestSupport.fail("显式代理请求失败", e.toString());
        } finally {
            api.close();
            fixture.close();
            fixtureThread.join(3000);
        }
    }

    private static void testNoOverrideMeansDirect() {
        AsmrTestSupport.section("无覆盖 + systemProxy=false 时直连");
        int closedPort = unusedPort();
        AsmrApi api = new AsmrApi("http://127.0.0.1:" + closedPort + "/api", null, false, 1500);
        try {
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> api.works(1, 5, "create_date", "desc"), "直连已关闭端口抛 IOException（未走代理）");
        } finally {
            api.close();
        }
    }

    // ------------------------------------------------------------------
    // fixture / helpers
    // ------------------------------------------------------------------

    private static int unusedPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (IOException e) {
            return 9;
        }
    }

    /**
     * 极简 HTTP 代理 fixture：接收绝对形式请求（{@code GET http://host:port/... HTTP/1.1}），
     * 记录请求行并回一份固定 works JSON。用原始 Socket 实现，不依赖 HttpServer 对
     * absolute-form URI 的处理细节。
     */
    private static final class ProxyFixture implements AutoCloseable, Runnable {
        private final ServerSocket serverSocket;
        private final int expectedConnections;
        private final CountDownLatch done = new CountDownLatch(1);
        private final CopyOnWriteArrayList<String> requestLines = new CopyOnWriteArrayList<>();

        ProxyFixture(int expectedConnections) throws IOException {
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            this.expectedConnections = expectedConnections;
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        boolean await(long millis) throws InterruptedException {
            return done.await(millis, TimeUnit.MILLISECONDS);
        }

        @Override
        public void run() {
            try {
                for (int i = 0; i < expectedConnections; i++) {
                    try (Socket socket = serverSocket.accept()) {
                        socket.setSoTimeout(5000);
                        BufferedReader reader = new BufferedReader(
                                new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                        String requestLine = reader.readLine();
                        requestLines.add(requestLine == null ? "" : requestLine);
                        String header;
                        while ((header = reader.readLine()) != null && !header.isEmpty()) {
                            // 丢弃请求头。
                        }
                        byte[] body = "{\"works\":[{\"id\":777,\"title\":\"代理作品\"}],"
                                .concat("\"pagination\":{\"currentPage\":1,\"pageSize\":5,\"totalCount\":1}}")
                                .getBytes(StandardCharsets.UTF_8);
                        String head = "HTTP/1.1 200 OK\r\n"
                                + "Content-Type: application/json; charset=utf-8\r\n"
                                + "Content-Length: " + body.length + "\r\n"
                                + "Connection: close\r\n\r\n";
                        OutputStream output = socket.getOutputStream();
                        output.write(head.getBytes(StandardCharsets.ISO_8859_1));
                        output.write(body);
                        output.flush();
                    }
                }
            } catch (IOException ignored) {
                // 断言由 requestLines / await 结果体现。
            } finally {
                done.countDown();
            }
        }

        @Override
        public void close() {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // 已关闭。
            }
        }
    }
}
