package io.tieringkv.webconsole.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/** 备份异步执行线程池（TD-091）：小并发、有界队列，避免导出打满请求线程。 */
@Configuration
public class AsyncConfig {

    @Bean(name = "backupExecutor")
    public Executor backupExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("backup-");
        // 严禁使用 CallerRunsPolicy：队列满时必须显式拒单（429），绝不劫持 Tomcat HTTP 线程同步跑数分钟备份（v6.5.2 P1-23）
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /** O3-B + v7.3.3 M4-P2-15：告警 Webhook 异步派发线程池，使用 AbortPolicy 由派发器记录告警且绝不静默丢弃已占位通知。 */
    @Bean(name = "alertWebhookExecutor")
    public Executor alertWebhookExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("alert-webhook-");
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /** Wave 2A H3：监控并发采集线程池，避免单个慢实例阻塞全量实例采样或拖垮租约续期。 */
    @Bean(name = "monitorCollectExecutor")
    public Executor monitorCollectExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(128);
        executor.setThreadNamePrefix("monitor-collect-");
        executor.setDaemon(true);
        // 使用 AbortPolicy 显式抛出 RejectedExecutionException，防止 DiscardPolicy 让 CompletableFuture 永不完成
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
