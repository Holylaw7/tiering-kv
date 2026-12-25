package io.tieringkv.pubsub;

import io.tieringkv.util.GlobMatcher;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 Pub/Sub broker（ADR-0282 + ADR-0404 B2-P1-8 + v7.3.3 M2-P1-13/14）：
 * <ul>
 *   <li>channel/pattern 订阅均受每连接与全局上限约束，并维护每订阅者反向索引，使 {@link #unsubscribeAll}
 *       为 O(自身订阅数) 而非全图扫描；</li>
 *   <li>{@link #publish} 对慢订阅者先校验队列字节预算再惰性单次克隆共享载荷，彻底消除 N×payload 放大；</li>
 *   <li>多模式重叠命中同一订阅者时自动去重，单次 PUBLISH 对单个订阅者至多投递一次。</li>
 * </ul>
 */
public final class PubSubBroker {

    public static final String SYSPROP_MAX_SUBS_PER_CONN = "tieringkv.pubsub.max-subscriptions-per-connection";
    public static final String ENV_MAX_SUBS_PER_CONN = "TIERING_PUBSUB_MAX_SUBSCRIPTIONS_PER_CONNECTION";
    public static final String SYSPROP_MAX_PATTERNS_PER_CONN = "tieringkv.pubsub.max-patterns-per-connection";
    public static final String ENV_MAX_PATTERNS_PER_CONN = "TIERING_PUBSUB_MAX_PATTERNS_PER_CONNECTION";
    public static final String SYSPROP_MAX_GLOBAL_SUBS = "tieringkv.pubsub.max-global-subscriptions";
    public static final String ENV_MAX_GLOBAL_SUBS = "TIERING_PUBSUB_MAX_GLOBAL_SUBSCRIPTIONS";
    public static final String SYSPROP_MAX_GLOBAL_PATTERNS = "tieringkv.pubsub.max-global-patterns";
    public static final String ENV_MAX_GLOBAL_PATTERNS = "TIERING_PUBSUB_MAX_GLOBAL_PATTERNS";

    public static final int DEFAULT_MAX_SUBS_PER_CONN = 256;
    public static final int DEFAULT_MAX_PATTERNS_PER_CONN = 64;
    public static final int DEFAULT_MAX_GLOBAL_SUBS = 16_384;
    public static final int DEFAULT_MAX_GLOBAL_PATTERNS = 1_024;

    private record PatternEntry(String literalPrefix, GlobMatcher.Compiled compiled, Set<Subscriber> subscribers) {
    }

    private final Map<String, Set<Subscriber>> channels = new ConcurrentHashMap<>();
    private final Map<String, PatternEntry> patterns = new ConcurrentHashMap<>();
    private final Map<Subscriber, Set<String>> subscriberChannels = new ConcurrentHashMap<>();
    private final Map<Subscriber, Set<String>> subscriberPatterns = new ConcurrentHashMap<>();
    private final AtomicInteger totalChannelSubs = new AtomicInteger();
    private final AtomicInteger totalPatternSubs = new AtomicInteger();
    private volatile PubSubForwarder forwarder = PubSubForwarder.noop();
    private volatile String nodeId = "local";

    public static int maxSubscriptionsPerConnection() {
        return resolvePositiveInt(SYSPROP_MAX_SUBS_PER_CONN, ENV_MAX_SUBS_PER_CONN, DEFAULT_MAX_SUBS_PER_CONN);
    }

    public static int maxPatternsPerConnection() {
        return resolvePositiveInt(SYSPROP_MAX_PATTERNS_PER_CONN, ENV_MAX_PATTERNS_PER_CONN, DEFAULT_MAX_PATTERNS_PER_CONN);
    }

    public static int maxGlobalSubscriptions() {
        return resolvePositiveInt(SYSPROP_MAX_GLOBAL_SUBS, ENV_MAX_GLOBAL_SUBS, DEFAULT_MAX_GLOBAL_SUBS);
    }

    public static int maxGlobalPatterns() {
        return resolvePositiveInt(SYSPROP_MAX_GLOBAL_PATTERNS, ENV_MAX_GLOBAL_PATTERNS, DEFAULT_MAX_GLOBAL_PATTERNS);
    }

    private static int resolvePositiveInt(String prop, String env, int fallback) {
        String raw = System.getProperty(prop);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(env);
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 非法值安全回退默认
            }
        }
        return fallback;
    }

    public int totalChannelSubscriptions() {
        return totalChannelSubs.get();
    }

    public int totalPatternSubscriptions() {
        return totalPatternSubs.get();
    }

    public void attachForwarder(PubSubForwarder forwarder,
                                String nodeId) {
        if (forwarder == null || nodeId == null
                || nodeId.isBlank()) {
            throw new IllegalArgumentException(
                    "forwarder and nodeId required");
        }
        this.forwarder = forwarder;
        this.nodeId = nodeId;
    }

    public int subscribe(String channel, Subscriber subscriber) {
        validate(channel, subscriber);
        int[] count = new int[1];
        boolean[] added = new boolean[1];
        channels.compute(channel, (ignored, existing) -> {
            Set<Subscriber> set = existing != null ? existing : new CopyOnWriteArraySet<>();
            if (!set.contains(subscriber) && totalChannelSubs.get() >= maxGlobalSubscriptions()) {
                throw new IllegalStateException("ERR max global pubsub subscriptions exceeded");
            }
            if (set.add(subscriber)) {
                added[0] = true;
                totalChannelSubs.incrementAndGet();
            }
            count[0] = set.size();
            return set;
        });
        if (added[0]) {
            subscriberChannels.computeIfAbsent(subscriber, ignored -> ConcurrentHashMap.newKeySet()).add(channel);
        }
        return count[0];
    }

    public int unsubscribe(String channel,
                           Subscriber subscriber) {
        validate(channel, subscriber);
        channels.computeIfPresent(channel, (ignored, existing) -> {
            if (existing.remove(subscriber)) {
                totalChannelSubs.decrementAndGet();
            }
            return existing.isEmpty() ? null : existing;
        });
        subscriberChannels.computeIfPresent(subscriber, (ignored, owned) -> {
            owned.remove(channel);
            return owned.isEmpty() ? null : owned;
        });
        return 0;
    }

    public int psubscribe(String pattern,
                          Subscriber subscriber) {
        validate(pattern, subscriber);
        int[] count = new int[1];
        boolean[] added = new boolean[1];
        patterns.compute(pattern, (key, existing) -> {
            PatternEntry entry = existing != null
                    ? existing
                    : new PatternEntry(literalPrefixOf(key), GlobMatcher.compile(key), new CopyOnWriteArraySet<>());
            if (!entry.subscribers().contains(subscriber) && totalPatternSubs.get() >= maxGlobalPatterns()) {
                throw new IllegalStateException("ERR max global pubsub patterns exceeded");
            }
            if (entry.subscribers().add(subscriber)) {
                added[0] = true;
                totalPatternSubs.incrementAndGet();
            }
            count[0] = entry.subscribers().size();
            return entry;
        });
        if (added[0]) {
            subscriberPatterns.computeIfAbsent(subscriber, ignored -> ConcurrentHashMap.newKeySet()).add(pattern);
        }
        return count[0];
    }

    public int punsubscribe(String pattern,
                            Subscriber subscriber) {
        validate(pattern, subscriber);
        patterns.computeIfPresent(pattern, (ignored, existing) -> {
            if (existing.subscribers().remove(subscriber)) {
                totalPatternSubs.decrementAndGet();
            }
            return existing.subscribers().isEmpty() ? null : existing;
        });
        subscriberPatterns.computeIfPresent(subscriber, (ignored, owned) -> {
            owned.remove(pattern);
            return owned.isEmpty() ? null : owned;
        });
        return 0;
    }

    /** 发布：投递给直接订阅者 + 匹配模式订阅者（去重单次投递 + 预算前零克隆 + 单份共享拷贝）。 */
    public int publish(String channel, byte[] message) {
        if (channel == null || channel.isBlank()
                || message == null) {
            throw new IllegalArgumentException(
                    "channel and message required");
        }
        long msgBytes = (long) channel.length() + message.length;
        byte[] sharedCopy = null;
        int receivers = 0;
        Set<Subscriber> direct = channels.get(channel);
        if (direct != null) {
            for (Subscriber subscriber : direct) {
                sharedCopy = deliver(subscriber, channel, message, sharedCopy, msgBytes);
                receivers++;
            }
        }
        if (!patterns.isEmpty()) {
            // 同订阅者命中多条重叠 pattern 时按单次模式投递去重（保留 direct+pattern 各自投递语义）
            Set<Subscriber> patternDelivered = Collections.newSetFromMap(new IdentityHashMap<>());
            for (PatternEntry entry : patterns.values()) {
                String prefix = entry.literalPrefix();
                if (!prefix.isEmpty() && !channel.startsWith(prefix)) {
                    continue;
                }
                if (entry.compiled().matches(channel)) {
                    for (Subscriber subscriber : entry.subscribers()) {
                        if (!patternDelivered.add(subscriber)) {
                            continue;
                        }
                        sharedCopy = deliver(subscriber, channel, message, sharedCopy, msgBytes);
                        receivers++;
                    }
                }
            }
        }
        forwarder.forward(nodeId, channel, message);
        return receivers;
    }

    private static byte[] deliver(Subscriber subscriber,
                                  String channel,
                                  byte[] rawMessage,
                                  byte[] sharedCopy,
                                  long msgBytes) {
        if (subscriber instanceof ConnectionSubscriber connSub) {
            if (!connSub.canAcceptBytes(msgBytes)) {
                // 超预算：零克隆直接走丢弃记账
                connSub.onTrustedSharedMessage(channel, rawMessage);
                return sharedCopy;
            }
            byte[] copy = sharedCopy != null ? sharedCopy : rawMessage.clone();
            connSub.onTrustedSharedMessage(channel, copy);
            return copy;
        }
        subscriber.onMessage(channel, rawMessage);
        return sharedCopy;
    }

    public int subscriberCount(String channel) {
        Set<Subscriber> set = channels.get(channel);
        return set == null ? 0 : set.size();
    }

    public int patternCount(String pattern) {
        PatternEntry entry = patterns.get(pattern);
        return entry == null ? 0 : entry.subscribers().size();
    }

    /** 退订全部：O(本订阅者自身订阅数) 清理，绝不扫描全局订阅图（v7.3.3 M2-P1-14）。 */
    public void unsubscribeAll(Subscriber subscriber) {
        if (subscriber == null) {
            return;
        }
        Set<String> ownedChannels = subscriberChannels.remove(subscriber);
        if (ownedChannels != null) {
            for (String channel : ownedChannels) {
                channels.computeIfPresent(channel, (ignored, existing) -> {
                    if (existing.remove(subscriber)) {
                        totalChannelSubs.decrementAndGet();
                    }
                    return existing.isEmpty() ? null : existing;
                });
            }
        }
        Set<String> ownedPatterns = subscriberPatterns.remove(subscriber);
        if (ownedPatterns != null) {
            for (String pattern : ownedPatterns) {
                patterns.computeIfPresent(pattern, (ignored, existing) -> {
                    if (existing.subscribers().remove(subscriber)) {
                        totalPatternSubs.decrementAndGet();
                    }
                    return existing.subscribers().isEmpty() ? null : existing;
                });
            }
        }
    }

    /** 清空全部订阅（测试隔离用）。 */
    public void clear() {
        channels.clear();
        patterns.clear();
        subscriberChannels.clear();
        subscriberPatterns.clear();
        totalChannelSubs.set(0);
        totalPatternSubs.set(0);
    }

    /** 通配：* 匹配任意串，? 匹配单字符（线性时间无 ReDoS，与 SCAN 一致）。 */
    static boolean patternMatches(String pattern,
                                  String channel) {
        return GlobMatcher.matches(pattern, channel);
    }

    private static String literalPrefixOf(String pattern) {
        int len = pattern.length();
        for (int i = 0; i < len; i++) {
            char c = pattern.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == '\\') {
                return pattern.substring(0, i);
            }
        }
        return pattern;
    }

    private static void validate(String name,
                                 Subscriber subscriber) {
        if (name == null || name.isBlank()
                || subscriber == null) {
            throw new IllegalArgumentException(
                    "name and subscriber required");
        }
    }
}
