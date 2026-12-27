package io.tieringkv.extension;

import io.tieringkv.config.TieringConfig;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.storage.StorageEngine;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 传递给 {@link ServerExtension} 的不可变启动上下文快照。
 */
public final class ServerExtensionContext {

    private final Map<String, String> cliArgs;
    private final Path configFile;
    private final TieringConfig tieringConfig;
    private final StorageEngine storage;
    private final MetricsRegistry coreMetrics;
    private final Function<String, String> sysProps;
    private final Function<String, String> env;

    public ServerExtensionContext(
            Map<String, String> cliArgs,
            Path configFile,
            TieringConfig tieringConfig,
            StorageEngine storage,
            MetricsRegistry coreMetrics,
            Function<String, String> sysProps,
            Function<String, String> env) {
        this.cliArgs = cliArgs == null ? Map.of() : Map.copyOf(cliArgs);
        this.configFile = configFile;
        this.tieringConfig = Objects.requireNonNull(tieringConfig, "tieringConfig required");
        this.storage = Objects.requireNonNull(storage, "storage required");
        this.coreMetrics = coreMetrics;
        this.sysProps = sysProps == null ? System::getProperty : sysProps;
        this.env = env == null ? System::getenv : env;
    }

    public Map<String, String> cliArgs() {
        return cliArgs;
    }

    public Path configFile() {
        return configFile;
    }

    public TieringConfig tieringConfig() {
        return tieringConfig;
    }

    public StorageEngine storage() {
        return storage;
    }

    public MetricsRegistry coreMetrics() {
        return coreMetrics;
    }

    public Function<String, String> sysProps() {
        return sysProps;
    }

    public Function<String, String> env() {
        return env;
    }
}
