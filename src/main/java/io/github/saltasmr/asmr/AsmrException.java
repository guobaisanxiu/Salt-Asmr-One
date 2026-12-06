package io.github.saltasmr.asmr;

import java.io.IOException;

/**
 * ASMR.ONE 客户端异常：网络失败、HTTP 非 2xx、响应解析失败等统一从这里抛出。
 *
 * <p>它是 {@link IOException} 的子类，因此调用方既可以按具体错误（状态码 / 详情）处理，
 * 也可以只按 IO 错误兜底。异常消息与 {@link #detail()} 永远不会包含 token、Cookie 或
 * 完整媒体地址。</p>
 */
public final class AsmrException extends IOException {

    private static final long serialVersionUID = 1L;

    /** 非 HTTP 错误（网络、超时、解析、客户端已关闭等）时状态码为 -1。 */
    private final int statusCode;

    /** 服务端返回的可读错误摘要，可能为 {@code null}。 */
    private final String detail;

    public AsmrException(String message) {
        this(message, -1, null, null);
    }

    public AsmrException(String message, Throwable cause) {
        this(message, -1, null, cause);
    }

    public AsmrException(String message, int statusCode) {
        this(message, statusCode, null, null);
    }

    public AsmrException(String message, int statusCode, String detail) {
        this(message, statusCode, detail, null);
    }

    public AsmrException(String message, int statusCode, String detail, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.detail = detail;
    }

    /** HTTP 状态码；非 HTTP 错误为 -1。 */
    public int statusCode() {
        return statusCode;
    }

    /** 服务端错误摘要（已截断、已清洗控制字符），可能为 {@code null}。 */
    public String detail() {
        return detail;
    }

    /** 是否是 HTTP 非 2xx 错误。 */
    public boolean isHttpError() {
        return statusCode >= 100 && statusCode <= 599;
    }
}
