package io.tieringkv.extension;

import io.tieringkv.command.Command;

import java.util.List;

/**
 * 服务端可选扩展启动期 SPI（v7.4.0 Innovation B）：
 * 通过 {@link java.util.ServiceLoader} 发现；默认未启用时必须保持零线程、零端口、零索引对象与零命令注册，
 * 严禁触碰核心 {@code GET/SET/CommandEngine} 热路径。
 */
public interface ServerExtension extends AutoCloseable {

    /** 扩展唯一标识（非空，用于日志、诊断与防重复注册）。 */
    String id();

    /**
     * 启动期按配置决定是否激活扩展并执行 Fail-Closed 配置校验。
     *
     * @return {@code true} 表示已启用并准备就绪；{@code false} 表示禁用（必须保持零资源分配）
     * @throws Exception 显式启用但配置非法时抛异常阻断启动
     */
    boolean initialize(ServerExtensionContext context) throws Exception;

    /**
     * 扩展向 {@code CommandRegistry} 注入的可选附加命令（仅在 {@link #initialize} 返回 {@code true} 后调用）。
     * MVP-1 不开放 RESP 命令，默认返回空列表，为后续版本保持向后兼容。
     */
    default List<Command> additionalCommands(ServerExtensionContext context) {
        return List.of();
    }

    /** 核心 RESP 服务监听就绪后启动扩展自身服务入口（如独立 loopback HTTP 服务）。 */
    void onStarted(ServerExtensionContext context) throws Exception;

    /**
     * 优雅停机在 WAL {@code flushAndForce / checkpoint} 前触发：停止接入新请求并排空在途写。
     *
     * @param drainTimeoutMillis 最大排空等待毫秒数
     * @return {@code true} 表示在预算内完全排空；{@code false} 表示仍有在途请求未完成
     */
    default boolean stopAccepting(long drainTimeoutMillis) {
        return true;
    }

    /** 可选只读 Prometheus 指标文本（未启用或无指标时返回空串）。 */
    default String prometheusMetrics() {
        return "";
    }

    @Override
    void close();
}
