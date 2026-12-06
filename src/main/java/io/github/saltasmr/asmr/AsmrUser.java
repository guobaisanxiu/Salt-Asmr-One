package io.github.saltasmr.asmr;

/**
 * ASMR.ONE 登录用户信息，对应 {@code POST/GET /auth/me} 响应里的 {@code user} 对象。
 *
 * <p>字段取自官方客户端（Yuro）的 {@code lib/data/models/auth/auth_resp/user.dart}：
 * {@code loggedIn}、{@code name}、{@code group}、{@code email}、{@code recommenderUuid}。
 * 缺省字段统一归一化为空串，不包含 token / 密码等凭据。</p>
 *
 * @param loggedIn        服务端是否认为已登录
 * @param name            用户名
 * @param group           用户组（例如普通用户 / 赞助者），可能为空
 * @param email           邮箱，可能为空（服务端有时返回非字符串）
 * @param recommenderUuid 推荐人 UUID，可能为空
 */
public record AsmrUser(
        boolean loggedIn,
        String name,
        String group,
        String email,
        String recommenderUuid
) {
    public AsmrUser {
        name = name == null ? "" : name;
        group = group == null ? "" : group;
        email = email == null ? "" : email;
        recommenderUuid = recommenderUuid == null ? "" : recommenderUuid;
    }

    /** 空用户（未登录 / 响应缺少用户信息时的兜底值）。 */
    public static AsmrUser anonymous() {
        return new AsmrUser(false, "", "", "", "");
    }
}
