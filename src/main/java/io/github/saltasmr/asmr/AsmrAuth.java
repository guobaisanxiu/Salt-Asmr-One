package io.github.saltasmr.asmr;

/**
 * 账号密码登录结果：用户信息 + 后续请求使用的 Bearer token。
 *
 * <p>由 {@link AsmrApi#login(String, String)} 返回。{@link #token()} 是原始 token，
 * 仅供插件侧写入宿主配置（{@code access.token}）；<b>不要打印、不要拼进异常或界面文案</b>。
 * 需要诊断信息时使用 {@link #maskedToken()} 或 {@link AsmrApi#getToken()}（均为脱敏值）。</p>
 *
 * @param user  登录用户；响应缺字段时为空用户而不是 {@code null}
 * @param token 原始 Bearer token；响应缺少 token 时 {@link AsmrApi#login} 会直接报错
 */
public record AsmrAuth(AsmrUser user, String token) {

    public AsmrAuth {
        user = user == null ? AsmrUser.anonymous() : user;
        token = token == null ? null : token.trim();
        if (token != null && token.isEmpty()) {
            token = null;
        }
    }

    /** 是否拿到了可用 token。 */
    public boolean hasToken() {
        return token != null;
    }

    /** 脱敏 token，只用于日志 / 界面诊断：保留末 4 位，其余用 {@code ***} 代替。 */
    public String maskedToken() {
        return mask(token);
    }

    private static String mask(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() <= 8) {
            return "***";
        }
        return "***" + value.substring(value.length() - 4);
    }
}
